package io.github.dongyuwei.samadhi.folder

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import io.github.dongyuwei.samadhi.crypto.CryptoException
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A regular file inside a locked tree. [name] is a display name, never a path. */
interface Doc {
  val id: String
  val name: String
  val size: Long
}

data class DocRef(
  override val id: String,
  override val name: String,
  override val size: Long,
) : Doc

/** A freshly created, empty file together with the stream that fills it. */
class OpenDoc(val doc: DocRef, val output: OutputStream) : Closeable {
  override fun close() = output.close()
}

/**
 * Access to one directory tree. The production implementation talks to the
 * Storage Access Framework; the engine only depends on this interface, which
 * is what makes it testable with plain java.io.
 *
 * Nothing is cached: every call goes to the source, so the provider is the
 * single source of truth about what exists.
 */
interface DocumentStore : Closeable {
  /** All regular files under the tree, depth-first. */
  fun listFiles(): List<Doc>

  /** Human-readable name of the tree (the folder the user picked). */
  fun displayName(): String

  fun openRead(doc: Doc): InputStream

  /**
   * Creates a new empty file in the same directory as [doc], opened for
   * writing. The caller must either rename it to its final name or delete it.
   */
  fun createSibling(doc: Doc, name: String): OpenDoc

  /** Names of the files that live in the same directory as [doc]. */
  fun siblingNames(doc: Doc): Set<String>

  /** Renames [doc] within its directory; providers may hand back a new id. */
  fun rename(doc: Doc, newName: String): Doc

  fun delete(doc: Doc)
}

/** Raised for anything that stops a folder job, with a user-presentable cause. */
class FolderException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * [DocumentStore] over the Storage Access Framework. Persisting the grant is
 * the caller's job; this class only resolves the tree and talks to
 * DocumentsContract.
 */
class SafDocumentStore(
  private val context: Context,
  /** The tree URI the user granted; also stored in the lock record. */
  val treeUri: Uri,
) : DocumentStore {
  private val resolver = context.contentResolver
  private val treeDocId: String = DocumentsContract.getTreeDocumentId(treeUri)

  private fun documentUri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)

  override fun displayName(): String = queryDocument(treeDocId)?.name ?: treeUri.lastPathSegment ?: "Folder"

  override fun listFiles(): List<Doc> {
    val files = ArrayList<Doc>()
    val pending = ArrayDeque<String>()
    pending.addLast(treeDocId)
    while (pending.isNotEmpty()) {
      for (child in childrenOf(pending.removeFirst())) {
        if (child.isDirectory) pending.addLast(child.doc.id) else files.add(child.doc)
      }
    }
    return files
  }

  private class Child(val doc: DocRef, val isDirectory: Boolean)

  private fun childrenOf(dirId: String): List<Child> {
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirId)
    return try {
      resolver.query(childrenUri, PROJECTION, null, null, null)?.use { cursor ->
        val idColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
        val nameColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
        val sizeColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_SIZE)
        val mimeColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
        val result = ArrayList<Child>()
        while (cursor.moveToNext()) {
          val mime = cursor.getString(mimeColumn) ?: ""
          val size = cursor.getLong(sizeColumn)
          result.add(
            Child(
              DocRef(cursor.getString(idColumn), cursor.getString(nameColumn) ?: "", if (size < 0) 0 else size),
              mime == Document.MIME_TYPE_DIR,
            ),
          )
        }
        result
      } ?: throw FolderException("Cannot read the folder")
    } catch (e: SecurityException) {
      throw FolderException("Permission to the folder was revoked", e)
    } catch (e: Exception) {
      throw if (e is FolderException) e else FolderException("Cannot read the folder", e)
    }
  }

  private fun queryDocument(id: String): DocRef? = try {
    resolver.query(documentUri(id), PROJECTION, null, null, null)?.use { cursor ->
      if (!cursor.moveToFirst()) return@use null
      DocRef(id, cursor.getString(1) ?: "", cursor.getLong(2))
    }
  } catch (e: Exception) {
    null
  }

  override fun openRead(doc: Doc): InputStream =
    resolver.openInputStream(documentUri(doc.id)) ?: throw FolderException("Cannot open ${doc.name}")

  override fun createSibling(doc: Doc, name: String): OpenDoc {
    val parentId = parentDirId(doc.id)
    val created = DocumentsContract.createDocument(resolver, documentUri(parentId), MIME_OCTET_STREAM, name)
      ?: throw FolderException("Cannot create a file next to ${doc.name}")
    val ref = DocRef(DocumentsContract.getDocumentId(created), name, 0)
    val output = try {
      resolver.openOutputStream(created, "w") ?: throw FolderException("Cannot write $name")
    } catch (e: Exception) {
      // Do not strand an empty document when its stream could not be opened.
      runCatching { DocumentsContract.deleteDocument(resolver, created) }
      throw e
    }
    return OpenDoc(ref, output)
  }

  override fun siblingNames(doc: Doc): Set<String> {
    val parentId = parentDirId(doc.id)
    return childrenOf(parentId).map { it.doc.name }.toHashSet()
  }

  /**
   * SAF has no "parent of" call, so the path is walked: the last entry before
   * the document itself is its directory. Falls back to the tree root.
   */
  private fun parentDirId(docId: String): String = try {
    val path = DocumentsContract.findDocumentPath(resolver, documentUri(docId)) ?: return treeDocId
    val ids = path.path ?: return treeDocId
    when {
      ids.size >= 2 -> ids[ids.size - 2]
      else -> treeDocId
    }
  } catch (e: Exception) {
    treeDocId
  }

  override fun rename(doc: Doc, newName: String): Doc {
    val renamed = DocumentsContract.renameDocument(resolver, documentUri(doc.id), newName)
      ?: throw FolderException("Cannot rename ${doc.name}")
    // The provider may have minted a new document id for the renamed file.
    return DocRef(DocumentsContract.getDocumentId(renamed), newName, doc.size)
  }

  override fun delete(doc: Doc) {
    if (!DocumentsContract.deleteDocument(resolver, documentUri(doc.id))) {
      throw FolderException("Cannot delete ${doc.name}")
    }
  }

  override fun close() = Unit

  companion object {
    private val PROJECTION = arrayOf(
      Document.COLUMN_DOCUMENT_ID,
      Document.COLUMN_DISPLAY_NAME,
      Document.COLUMN_SIZE,
      Document.COLUMN_MIME_TYPE,
    )
    private const val MIME_OCTET_STREAM = "application/octet-stream"
  }
}

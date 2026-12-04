package io.github.dongyuwei.samadhi.folder

import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.crypto.CryptoException
import io.github.dongyuwei.samadhi.crypto.EncryptMeta
import io.github.dongyuwei.samadhi.crypto.FileCrypto
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * [DocumentStore] over a plain directory. Unit tests use it to drive the real
 * engine; nothing in the app ships a java.io store for user data.
 */
open class FileDocumentStore(private val root: File) : DocumentStore {
  open override fun displayName(): String = root.name

  open override fun listFiles(): List<Doc> {
    if (!root.isDirectory) throw FolderException("Folder does not exist")
    return root.walkTopDown()
      .onFail { _, _ -> }
      .filter { it.isFile }
      .map { DocRef(fileId(it), it.name, it.length()) }
      .toList()
  }

  open override fun openRead(doc: Doc): InputStream = FileInputStream(fileOf(doc.id))

  open override fun createSibling(doc: Doc, name: String): OpenDoc {
    val parent = fileOf(doc.id).parentFile ?: throw FolderException("No parent directory")
    val created = File(parent, name)
    if (!created.createNewFile()) throw FolderException("Cannot create $name")
    return OpenDoc(DocRef(fileId(created), name, 0), FileOutputStream(created))
  }

  open override fun siblingNames(doc: Doc): Set<String> =
    fileOf(doc.id).parentFile?.listFiles()?.map { it.name }?.toHashSet() ?: emptySet()

  open override fun rename(doc: Doc, newName: String): Doc {
    val source = fileOf(doc.id)
    val target = File(source.parentFile, newName)
    if (!source.renameTo(target)) throw FolderException("Cannot rename ${doc.name}")
    return DocRef(fileId(target), newName, target.length())
  }

  open override fun delete(doc: Doc) {
    if (!fileOf(doc.id).delete()) throw FolderException("Cannot delete ${doc.name}")
  }

  override fun close() = Unit

  private fun fileId(file: File): String = file.relativeToOrNull(root)?.path ?: throw FolderException("Outside the folder")

  private fun fileOf(id: String): File {
    val file = File(root, id)
    if (!file.canonicalPath.startsWith(root.canonicalPath + File.separator)) throw FolderException("Outside the folder")
    return file
  }
}

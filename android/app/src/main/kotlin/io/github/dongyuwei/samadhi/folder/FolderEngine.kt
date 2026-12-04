package io.github.dongyuwei.samadhi.folder

import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.crypto.EncryptMeta
import io.github.dongyuwei.samadhi.crypto.FileCrypto
import io.github.dongyuwei.samadhi.crypto.FileHeader
import java.io.IOException

/** What a scan found in a locked tree. */
data class ScanResult(val plainFiles: List<Doc>, val containers: List<Doc>)

/** Why a single file could not be processed. */
data class FileFailure(val name: String, val reason: String)

/**
 * Encrypts and decrypts files inside a locked tree (design.md §6).
 *
 * One rule keeps data safe: the original is only deleted after the file that
 * replaces it has been written completely and read back successfully. A
 * crash, a full disk or a revoked permission therefore never destroys the
 * only copy. Interrupted runs leave `*.samadhi.tmp` files behind; [scan]
 * reports them so they can be cleaned up, and every operation is safe to retry.
 */
class FolderEngine(private val crypto: FileCrypto) {

  /** Leftovers of interrupted runs; never user data, because originals are deleted last. */
  fun leftovers(store: DocumentStore): List<Doc> = scan(store).leftovers

  /**
   * Encrypts [doc] in place and returns the resulting container. On any
   * failure the original is untouched and the temporary file is removed.
   */
  fun encryptFile(store: DocumentStore, doc: Doc, meta: EncryptMeta): Doc {
    require(!isTempName(doc.name) && !doc.name.endsWith(FileCrypto.ENCRYPTED_SUFFIX)) {
      "${doc.name} is already processed"
    }
    val created = store.createSibling(doc, randomName() + FileCrypto.TEMP_SUFFIX)
    var staged: Doc = created.doc
    try {
      val size = created.use {
        // The file's real name is what gets sealed, never anything the caller passes in.
        store.openRead(doc).use { input ->
          crypto.encrypt(input, it.output, meta.copy(plaintextSize = doc.size, originalName = doc.name))
        }
      }
      if (size != doc.size) throw IOException("${doc.name} changed while it was being encrypted")
      verify(store, staged)
      store.delete(doc)
      val container = store.rename(staged, randomName() + FileCrypto.ENCRYPTED_SUFFIX)
      staged = container
      return container
    } finally {
      // `staged` only still names the temporary file when the run did not complete.
      if (staged.name.endsWith(FileCrypto.TEMP_SUFFIX)) runCatching { store.delete(staged) }
    }
  }

  /** Reads a container's authenticated header without decrypting the content. */
  fun readHeader(store: DocumentStore, doc: Doc, vaultId: String): ContainerInfo =
    store.openRead(doc).use { input ->
      crypto.open(input, vaultId).use { reader ->
        ContainerInfo(reader.header, reader.originalName)
      }
    }

  /** Throws unless the whole container decrypts and authenticates. */
  fun verify(store: DocumentStore, doc: Doc) {
    store.openRead(doc).use { input -> crypto.open(input).use { it.verify() } }
  }

  /**
   * Decrypts [doc] in place and returns the restored file name. The caller has
   * already checked that the lock has expired ([ContainerInfo.lockedUntil])
   * and that [info] belongs to the right lock. A name clash with an existing
   * file is resolved by appending " (n)".
   */
  fun decryptFile(store: DocumentStore, doc: Doc, info: ContainerInfo): String {
    val target = availableName(store.siblingNames(doc), info.originalName)
    val created = store.createSibling(doc, randomName() + FileCrypto.DECRYPT_TEMP_SUFFIX)
    var staged: Doc = created.doc
    try {
      created.use {
        store.openRead(doc).use { input ->
          crypto.open(input, info.header.vaultId).use { reader -> reader.copyTo(it.output) }
        }
      }
      // GCM authenticated the whole stream only when copyTo returned; now make sure
      // the provider really stored every plaintext byte before the only encrypted
      // copy is removed.
      val restored = sizeOf(store, staged)
      check(restored == info.header.size) { "Restored file has $restored bytes, expected ${info.header.size}" }
      store.delete(doc)
      staged = store.rename(staged, target)
      return staged.name
    } finally {
      if (isTempName(staged.name)) runCatching { store.delete(staged) }
    }
  }

  private fun randomName(): String = Crypto.randomHex(8)

  /** "a.txt", "a (1).txt", "a (2).txt", … keeping the extension. */
  private fun availableName(taken: Set<String>, wanted: String): String {
    if (wanted !in taken) return wanted
    val dot = wanted.lastIndexOf('.').takeIf { it > 0 } ?: wanted.length
    val base = wanted.substring(0, dot)
    val ext = wanted.substring(dot)
    var n = 1
    while ("$base ($n)$ext" in taken) n++
    return "$base ($n)$ext"
  }

  private fun sizeOf(store: DocumentStore, doc: Doc): Long =
    store.openRead(doc).use { input ->
      var total = 0L
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        total += n
      }
      total
    }

  /** Authenticated facts about a container. */
  class ContainerInfo(val header: FileHeader, val originalName: String) {
    val lockedUntil: Long get() = header.lockedUntil
  }

  /** What the names in a tree say about its files. */
  data class ScanResult(val plainFiles: List<Doc>, val containers: List<Doc>, val leftovers: List<Doc>)

  companion object {
    /** Classifies every file by name. Needs no key, so it is safe to call at any time. */
    fun scan(store: DocumentStore): ScanResult {
      val plain = ArrayList<Doc>()
      val containers = ArrayList<Doc>()
      val leftovers = ArrayList<Doc>()
      for (doc in store.listFiles()) {
        when {
          doc.name.endsWith(FileCrypto.ENCRYPTED_SUFFIX) -> containers.add(doc)
          isTempName(doc.name) -> leftovers.add(doc)
          else -> plain.add(doc)
        }
      }
      return ScanResult(plain, containers, leftovers)
    }

    fun isTempName(name: String): Boolean =
      name.endsWith(FileCrypto.TEMP_SUFFIX) || name.endsWith(FileCrypto.DECRYPT_TEMP_SUFFIX)
  }
}

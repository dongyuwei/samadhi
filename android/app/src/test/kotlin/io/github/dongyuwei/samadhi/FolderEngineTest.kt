package io.github.dongyuwei.samadhi

import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.crypto.CryptoException
import io.github.dongyuwei.samadhi.crypto.EncryptMeta
import io.github.dongyuwei.samadhi.crypto.FileCrypto
import io.github.dongyuwei.samadhi.folder.Doc
import io.github.dongyuwei.samadhi.folder.DocRef
import io.github.dongyuwei.samadhi.folder.FileDocumentStore
import io.github.dongyuwei.samadhi.folder.FolderEngine
import io.github.dongyuwei.samadhi.folder.OpenDoc
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.Random

class FolderEngineTest {
  private val masterKey = Crypto.randomBytes(Crypto.KEY_BYTES)
  private val otherKey = Crypto.randomBytes(Crypto.KEY_BYTES)
  private lateinit var root: File
  private lateinit var store: FileDocumentStore
  private val engine = FolderEngine(FileCrypto(masterKey))
  private val deadline = 1_900_000_000_000L
  private val meta = EncryptMeta("", 0, "lock-1", deadline, "vault-A")

  @Before
  fun setUp() {
    root = Files.createTempDirectory("samadhi-folder").toFile()
    store = FileDocumentStore(root)
  }

  private fun write(path: String, size: Int, seed: Long = path.hashCode().toLong()): ByteArray {
    val file = File(root, path).apply { parentFile!!.mkdirs() }
    val bytes = ByteArray(size).also { Random(seed).nextBytes(it) }
    file.writeBytes(bytes)
    return bytes
  }

  private fun names(): Set<String> = store.listFiles().map { it.name }.toSet()

  @Test
  fun encryptThenDecryptRestoresTheOriginalEverywhere() {
    val a = write("notes.txt", 100)
    val b = write("photos/2024/img.jpg", 200_000)
    val c = write("photos/empty", 0)

    val plain = FolderEngine.scan(store).plainFiles
    assertEquals(3, plain.size)
    for (doc in plain) engine.encryptFile(store, doc, meta)

    val scan = FolderEngine.scan(store)
    assertEquals(0, scan.plainFiles.size)
    assertEquals(3, scan.containers.size)
    assertTrue(names().all { it.endsWith(".samadhi") })
    assertTrue(names().none { it.contains("notes") || it.contains("img") })

    for (container in scan.containers) {
      val info = engine.readHeader(store, container, "vault-A")
      assertEquals(deadline, info.lockedUntil)
      assertEquals("lock-1", info.header.lockId)
      engine.decryptFile(store, container, info)
    }
    assertTrue(names().containsAll(listOf("notes.txt", "img.jpg", "empty")))
    assertArrayEquals(a, File(root, "notes.txt").readBytes())
    assertArrayEquals(b, File(root, "photos/2024/img.jpg").readBytes())
    assertArrayEquals(c, File(root, "photos/empty").readBytes())
    assertEquals(0, store.listFiles().size - 3)
  }

  @Test
  fun containerNeedsTheRightVault() {
    write("secret.txt", 50).let { }
    val doc = FolderEngine.scan(store).plainFiles.single()
    val container = engine.encryptFile(store, doc, meta)
    assertThrows(CryptoException::class.java) { engine.readHeader(store, container, "vault-B") }
    assertThrows(CryptoException::class.java) {
      FileCrypto(otherKey).open(store.openRead(container)).use { it.verify() }
    }
    // Even with the right vault id in the argument, the wrong key cannot open it.
    assertEquals(deadline, engine.readHeader(store, container, "vault-A").lockedUntil)
  }

  @Test
  fun restoredNameClashesGetASuffixInsteadOfOverwriting() {
    write("report.txt", 10, seed = 1)
    val doc = FolderEngine.scan(store).plainFiles.single()
    val container = engine.encryptFile(store, doc, meta)

    // Someone drops a new "report.txt" into the folder while it is locked.
    write("report.txt", 20, seed = 2)
    engine.decryptFile(store, container, engine.readHeader(store, container, "vault-A"))

    assertEquals(setOf("report.txt", "report (1).txt"), names())
    assertArrayEquals(ByteArray(20).also { Random(2).nextBytes(it) }, File(root, "report.txt").readBytes())
    assertArrayEquals(ByteArray(10).also { Random(1).nextBytes(it) }, File(root, "report (1).txt").readBytes())
  }

  @Test
  fun aFailedEncryptionLeavesTheOriginalUntouched() {
    val original = write("important.txt", 5_000)
    val doc = FolderEngine.scan(store).plainFiles.single()
    val broken = object : FileDocumentStore(root) {
      override fun createSibling(doc: Doc, name: String): OpenDoc = throw java.io.IOException("disk full")
    }
    assertThrows(java.io.IOException::class.java) { engine.encryptFile(broken, doc, meta) }
    assertArrayEquals(original, File(root, "important.txt").readBytes())
    assertEquals(setOf("important.txt"), names())
  }

  @Test
  fun aFailedVerificationNeverDeletesThePlaintext() {
    val original = write("important.txt", 5_000)
    val doc = FolderEngine.scan(store).plainFiles.single()
    // Corrupt whatever gets written to the staging file: verification must catch it.
    val corrupting = object : FileDocumentStore(root) {
      override fun createSibling(doc: Doc, name: String): OpenDoc {
        val created = super.createSibling(doc, name)
        return OpenDoc(created.doc, object : OutputStream() {
          override fun write(b: Int) = created.output.write(b)
          override fun write(b: ByteArray, off: Int, len: Int) {
            val copy = b.copyOfRange(off, off + len)
            if (copy.isNotEmpty()) copy[copy.size / 2] = (copy[copy.size / 2].toInt() xor 0x5a).toByte()
            created.output.write(copy, 0, len)
          }
          override fun close() = created.output.close()
        })
      }
    }
    assertThrows(Exception::class.java) { engine.encryptFile(corrupting, doc, meta) }
    assertArrayEquals(original, File(root, "important.txt").readBytes())
    assertEquals(setOf("important.txt"), names())
  }

  @Test
  fun aFailedDecryptionKeepsTheContainer() {
    write("doc.txt", 1_000)
    val doc = FolderEngine.scan(store).plainFiles.single()
    val container = engine.encryptFile(store, doc, meta)
    val info = engine.readHeader(store, container, "vault-A")
    val bytes = File(root, container.id).readBytes()
    bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
    File(root, container.id).writeBytes(bytes)

    assertThrows(CryptoException::class.java) { engine.decryptFile(store, container, info) }
    assertEquals(setOf(container.name), names())
  }

  @Test
  fun interruptedRunsLeaveOnlyTempFilesAndCanBeCleaned() {
    write("keep.txt", 10)
    File(root, "abc.samadhi.tmp").writeBytes(byteArrayOf(1, 2, 3))
    File(root, "def.samadhi.restoring").writeBytes(byteArrayOf(4))
    assertEquals(2, FolderEngine.scan(store).leftovers.size)
    assertEquals(1, FolderEngine.scan(store).plainFiles.size)
    for (leftover in FolderEngine.scan(store).leftovers) store.delete(leftover)
    assertEquals(setOf("keep.txt"), names())
  }

  @Test
  fun aFailureLeavesNoStagingFileBehind() {
    write("a.txt", 100)
    write("b.txt", 100)
    val denying = object : FileDocumentStore(root) {
      override fun openRead(doc: Doc): InputStream {
        if (doc.name == "a.txt") throw java.io.FileNotFoundException("gone")
        return super.openRead(doc)
      }
    }
    val a = FolderEngine.scan(denying).plainFiles.first { it.name == "a.txt" }
    assertThrows(java.io.FileNotFoundException::class.java) { engine.encryptFile(denying, a, meta) }
    // Nothing was touched, and the staging file was cleaned up.
    assertEquals(setOf("a.txt", "b.txt"), names())
    assertEquals(0, FolderEngine.scan(store).leftovers.size)
  }

  @Test
  fun stagingFilesAreNeverTreatedAsContent() {
    write("x.txt", 10)
    File(root, "stage.samadhi.tmp").writeBytes(ByteArray(5))
    assertEquals(listOf("x.txt"), FolderEngine.scan(store).plainFiles.map { it.name })
  }

  @Test
  fun encryptingATempOrContainerIsRefused() {
    write("y.txt", 10)
    val doc = FolderEngine.scan(store).plainFiles.single()
    val container = engine.encryptFile(store, doc, meta)
    assertThrows(IllegalArgumentException::class.java) { engine.encryptFile(store, container, meta) }
  }

  @Test
  fun docRefSizeIsTakenFromDisk() {
    write("z.bin", 1234)
    val doc = store.listFiles().single()
    assertEquals(1234L, doc.size)
    assertTrue(doc is DocRef)
  }
}

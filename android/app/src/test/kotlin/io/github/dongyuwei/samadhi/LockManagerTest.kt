package io.github.dongyuwei.samadhi

import io.github.dongyuwei.samadhi.locks.LockManager
import io.github.dongyuwei.samadhi.locks.LockRecord
import io.github.dongyuwei.samadhi.locks.LockStore
import io.github.dongyuwei.samadhi.locks.LockStoreFile
import io.github.dongyuwei.samadhi.locks.LockType
import io.github.dongyuwei.samadhi.locks.StillLockedException
import io.github.dongyuwei.samadhi.storage.SignedFile
import io.github.dongyuwei.samadhi.storage.TamperedException
import io.github.dongyuwei.samadhi.time.TrustedTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class LockManagerTest {
  private val start = 1_800_000_000_000L
  private val clock = FakeClock(start)
  private lateinit var dir: File
  private lateinit var file: File
  private lateinit var time: TrustedTime
  private lateinit var lockStore: LockStore
  private lateinit var manager: LockManager

  @Before
  fun setUp() {
    dir = newTempDir("locks")
    file = File(dir, "locks.json")
    time = TrustedTime(MemoryTimeStore(), clock)
    lockStore = LockStore(SignedFile(file, TestMac(), LockStoreFile.serializer()))
    manager = LockManager(lockStore, time)
  }

  private fun appLock(duration: Long = 60_000) = LockRecord(
    id = "zhihu",
    type = LockType.APP,
    createdAt = time.now(),
    lockedUntil = time.now() + duration,
    packageName = "com.zhihu.android",
    appLabel = "知乎",
  )

  @Test
  fun addAndQuery() {
    manager.add(appLock())
    manager.add(LockRecord("net", LockType.NETWORK, time.now(), time.now() + 1000))
    assertEquals(2, manager.locks().size)
    assertEquals("com.zhihu.android", manager.get("zhihu")?.packageName)
    assertEquals(1, manager.active(LockType.APP).size)
    assertEquals(0, manager.expired(LockType.APP).size)
    manager.remove("zhihu")
    assertEquals(1, manager.locks().size)
  }

  @Test
  fun nothingUnlocksBeforeTheDeadline() {
    val lock = appLock()
    manager.add(lock)
    clock.advance(59_999)
    val exception = assertThrows(StillLockedException::class.java) { manager.assertUnlockable(lock) }
    assertEquals(start + 60_000, exception.lockedUntil)
    assertEquals(1, manager.active(LockType.APP).size)

    clock.advance(1)
    manager.assertUnlockable(lock)
    assertEquals(1, manager.expired(LockType.APP).size)
  }

  @Test
  fun movingTheClockForwardDoesNotExpireALock() {
    val lock = appLock()
    manager.add(lock)
    clock.wall += 30L * 24 * 3600 * 1000
    clock.elapsed += 1_000
    assertThrows(StillLockedException::class.java) { manager.assertUnlockable(lock) }
  }

  @Test
  fun locksOnlyEverExtend() {
    manager.add(appLock())
    manager.extend("zhihu", start + 120_000)
    assertEquals(start + 120_000, manager.get("zhihu")?.lockedUntil)
    assertThrows(IllegalArgumentException::class.java) { manager.extend("zhihu", start + 60_000) }
  }

  @Test
  fun editsPersistAcrossRestart() {
    manager.add(appLock())
    val again = LockManager(LockStore(SignedFile(file, TestMac(), LockStoreFile.serializer())), time)
    assertEquals("知乎", again.get("zhihu")?.appLabel)
  }

  @Test
  fun editingTheFileFailsClosed() {
    manager.add(appLock())
    val raw = file.readText()
    file.writeText(raw.replace("com.zhihu.android", "com.other.app     "))

    val again = LockManager(LockStore(SignedFile(file, TestMac(), LockStoreFile.serializer())), time)
    assertTrue(again.store.tampered)
    assertTrue(again.locks().isEmpty())
    assertThrows(TamperedException::class.java) { again.add(appLock()) }
    assertThrows(TamperedException::class.java) { again.assertUnlockable(appLock()) }
  }

  @Test
  fun missingFileIsAFreshInstallButAnythingUnreadableFailsClosed() {
    assertFalse(LockStore(SignedFile(file, TestMac(), LockStoreFile.serializer())).tampered)

    for (content in listOf("", "{\"locks\":[]}", "samadhi-signed-v1\nAAAA\nnot json", "samadhi-signed-v1")) {
      file.writeText(content)
      assertTrue(content, LockStore(SignedFile(file, TestMac(), LockStoreFile.serializer())).tampered)
    }
  }

  @Test
  fun tamperedTimeAnchorsAlsoBlockUnlocks() {
    val lock = appLock()
    manager.add(lock)
    clock.advance(120_000)
    (timeStore()).tampered = true
    // TrustedTime only notices on its next load; a fresh instance sees it immediately.
    val freshTime = TrustedTime(timeStore(), clock)
    val fresh = LockManager(lockStore, freshTime)
    assertTrue(fresh.tampered)
    assertThrows(TamperedException::class.java) { fresh.assertUnlockable(lock) }
  }

  private fun timeStore(): MemoryTimeStore = MemoryTimeStore().also { it.tampered = true }

  @Test
  fun recordsAreValidated() {
    assertThrows(IllegalArgumentException::class.java) {
      LockRecord("x", LockType.APP, start, start + 1)
    }
    assertThrows(IllegalArgumentException::class.java) {
      LockRecord("x", LockType.FOLDER, start, start + 1)
    }
    assertThrows(IllegalArgumentException::class.java) {
      LockRecord("x", LockType.NETWORK, start, start)
    }
  }
}

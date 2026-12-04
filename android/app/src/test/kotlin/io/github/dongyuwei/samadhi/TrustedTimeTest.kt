package io.github.dongyuwei.samadhi

import io.github.dongyuwei.samadhi.time.ClockSource
import io.github.dongyuwei.samadhi.time.TrustedTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TrustedTimeTest {
  private val start = 1_800_000_000_000L
  private lateinit var clock: FakeClock
  private lateinit var store: MemoryTimeStore
  private lateinit var time: TrustedTime

  @Before
  fun setUp() {
    clock = FakeClock(start)
    store = MemoryTimeStore()
    time = TrustedTime(store, clock)
  }

  @Test
  fun followsTheMonotonicClockNotTheWallClock() {
    assertEquals(start, time.now())
    clock.advance(60_000)
    assertEquals(start + 60_000, time.now())

    // Moving the system clock a month ahead buys exactly nothing.
    clock.wall += 30L * 24 * 3600 * 1000
    clock.elapsed += 1_000
    assertEquals(start + 61_000, time.now())

    // Neither does moving it back.
    clock.wall -= 60L * 24 * 3600 * 1000
    clock.elapsed += 1_000
    assertEquals(start + 62_000, time.now())
  }

  @Test
  fun driftFromTinyWallClockAdjustmentsIsIgnored() {
    assertEquals(start, time.now())
    clock.advance(10_000)
    clock.wall += TrustedTime.TOLERANCE_MS - 1 // normal NTP-sized correction
    clock.elapsed += 1_000
    assertEquals(start + 11_000, time.now())
  }

  @Test
  fun wallClockAgreementIsReported() {
    assertTrue(time.isWallClockTrusted())
    clock.wall += TrustedTime.TOLERANCE_MS + 1
    assertFalse(time.isWallClockTrusted())
  }

  @Test
  fun rebootWithTheClockSetBackCannotRewindTime() {
    clock.advance(3_600_000)
    assertEquals(start + 3_600_000, time.now())

    clock.boot = 2
    clock.elapsed = 2_000
    clock.wall = start - 24 * 3600_000L
    assertTrue(time.now() >= start + 3_600_000)
    assertEquals(start + 3_600_000, time.now())
  }

  @Test
  fun rebootWithoutBootCounterIsDetectedFromTheMonotonicClock() {
    clock.advance(10_000)
    val noCounter = object : ClockSource {
      var wall = clock.wall
      var elapsed = clock.elapsed
      override fun wall(): Long = wall
      override fun elapsed(): Long = elapsed
      override fun bootCount(): Int? = null
    }
    val time = TrustedTime(store, noCounter)
    assertEquals(start + 10_000, time.now())

    noCounter.elapsed = 500 // elapsedRealtime restarted
    noCounter.wall = start + 20_000
    assertEquals(start + 20_000, time.now())
  }

  @Test
  fun networkTimePullsBackAClockThatWasJumpedForwardBeforeReboot() {
    clock.boot = 2
    clock.elapsed = 1_000
    clock.wall = start + 30L * 24 * 3600 * 1000
    val jumped = time.now()

    val trueTime = start + 60_000
    assertTrue(time.applyNetworkSample(trueTime))
    val pulled = time.now()
    assertEquals(trueTime, pulled)
    assertTrue(pulled < jumped)
  }

  @Test
  fun networkTimeNeverMovesTimeForward() {
    clock.advance(1_000)
    assertFalse(time.applyNetworkSample(start + 30L * 24 * 3600 * 1000))
    assertEquals(start + 1_000, time.now())
  }

  @Test
  fun networkSampleWithinToleranceChangesNothing() {
    assertFalse(time.applyNetworkSample(start - TrustedTime.TOLERANCE_MS))
    assertEquals(start, time.now())
  }

  @Test
  fun networkSampleLowersTheFloorUsedByLaterReboots() {
    val trueTime = start + 10_000
    clock.advance(10_000)
    time.applyNetworkSample(trueTime)

    clock.boot = 2
    clock.elapsed = 0
    clock.wall = trueTime - 3600_000
    assertEquals(trueTime, time.now())
  }

  @Test
  fun wallClockChangesAreCountedButDoNotAffectTime() {
    assertEquals(start, time.now())
    clock.wall += 3_600_000
    assertTrue(time.onWallClockChanged())
    clock.wall = start // put back
    assertFalse(time.onWallClockChanged())
    assertEquals(1, time.tamperEvents())
    assertEquals(start, time.now())
  }

  @Test
  fun stateSurvivesRestart() {
    clock.advance(60_000)
    time.now()
    val again = TrustedTime(store, clock)
    clock.advance(1_000)
    assertEquals(start + 61_000, again.now())
  }

  @Test
  fun lastReportedTimeIsPersistedSoARestartCannotRewind() {
    clock.advance(10 * 60_000)
    time.now()
    val again = TrustedTime(store, clock)
    // A new process with the persisted state, but a device that "lost" 5 minutes of wall clock.
    again.now()
    clock.wall = start + 5 * 60_000
    clock.elapsed += 0
    assertTrue(again.now() >= start + 10 * 60_000)
  }

  @Test
  fun tamperedAnchorsAreReportedAndTimeRestartsFromTheWallClock() {
    store.tampered = true
    clock.wall = start + 5_000
    assertTrue(time.isTampered())
    assertEquals(start + 5_000, time.now())
  }
}

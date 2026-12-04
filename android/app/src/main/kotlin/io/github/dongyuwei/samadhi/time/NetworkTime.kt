package io.github.dongyuwei.samadhi.time

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Best-effort true time from HTTPS `Date` headers (design.md §9.2).
 *
 * Responses are authenticated by TLS, so the only way to feed us a false time
 * is to break TLS for these hosts. The sample is used exclusively to pull the
 * trusted time *back* when the device runs ahead, never to move it forward.
 */
class NetworkTime(
  private val hosts: List<String> = DEFAULT_HOSTS,
  private val timeoutMs: Int = 5_000,
) {
  /**
   * @param earliest the smallest time any host reported: the safest lower bound
   * @param latest the largest time any host reported: used to detect a fast device clock
   */
  data class Sample(val earliest: Long, val latest: Long, val count: Int)

  /** Null when fewer than two hosts answered. */
  suspend fun fetch(): Sample? = withContext(Dispatchers.IO) {
    val times = coroutineScope {
      hosts.map { host ->
        async { dateHeader(host) }
      }.mapNotNull { it.await() }
    }
    if (times.size < 2) return@withContext null
    val sorted = times.sorted()
    Sample(sorted.first(), sorted.last(), sorted.size)
  }

  private fun dateHeader(host: String): Long? = try {
    val url = URL("https://$host/?_samadhi=${System.nanoTime()}")
    val connection = (url.openConnection() as HttpsURLConnection).apply {
      requestMethod = "HEAD"
      connectTimeout = timeoutMs
      readTimeout = timeoutMs
      instanceFollowRedirects = false
      setRequestProperty("Cache-Control", "no-cache, no-store")
      setRequestProperty("Pragma", "no-cache")
    }
    try {
      connection.responseCode
      val date = connection.date
      if (date > MIN_PLAUSIBLE) date else null
    } finally {
      connection.disconnect()
    }
  } catch (e: Exception) {
    null
  }

  companion object {
    /** Reachable from mainland China and elsewhere alike. */
    val DEFAULT_HOSTS = listOf("www.baidu.com", "www.qq.com", "github.com", "www.cloudflare.com")
    private const val MIN_PLAUSIBLE = 1_600_000_000_000L // 2020-09-13
  }
}

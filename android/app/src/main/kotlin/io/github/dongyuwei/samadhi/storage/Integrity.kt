package io.github.dongyuwei.samadhi.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.dongyuwei.samadhi.crypto.Crypto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/** Signed data was modified or has the wrong key. Everything derived from it must be distrusted. */
class TamperedException(message: String = "Data failed the integrity check") : IOException(message)

interface IntegrityMac {
  fun sign(data: ByteArray): ByteArray
  fun verify(data: ByteArray, tag: ByteArray): Boolean
}

/** HMAC-SHA256 with a key that never leaves the Android Keystore. */
class KeystoreIntegrityMac(private val alias: String = DEFAULT_ALIAS) : IntegrityMac {
  private val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

  private fun key(): SecretKey {
    (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, PROVIDER)
    generator.init(
      KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY).build()
    )
    return generator.generateKey()
  }

  private fun mac(): Mac = Mac.getInstance("HmacSHA256").apply { init(key()) }

  override fun sign(data: ByteArray): ByteArray = mac().doFinal(data)

  override fun verify(data: ByteArray, tag: ByteArray): Boolean = Crypto.constantTimeEquals(sign(data), tag)

  fun delete() {
    if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
  }

  companion object {
    private const val PROVIDER = "AndroidKeyStore"
    const val DEFAULT_ALIAS = "samadhi.integrity.v1"
  }
}

/**
 * A small JSON document authenticated with [IntegrityMac] and written
 * atomically. File layout: `v1\n<base64url tag>\n<json>`. Loading throws
 * [TamperedException] instead of returning anything unverified.
 */
class SignedFile<T>(
  private val file: File,
  private val mac: IntegrityMac,
  private val serializer: KSerializer<T>,
) {
  private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

  fun exists(): Boolean = file.isFile

  fun load(): T {
    val text = file.readText()
    val firstNewline = text.indexOf('\n')
    val secondNewline = text.indexOf('\n', firstNewline + 1)
    if (firstNewline < 0 || secondNewline < 0 || text.substring(0, firstNewline) != FORMAT) {
      throw TamperedException("Unrecognised file format")
    }
    val tag = try {
      Crypto.decode(text.substring(firstNewline + 1, secondNewline))
    } catch (e: IllegalArgumentException) {
      throw TamperedException("Malformed tag")
    }
    val payload = text.substring(secondNewline + 1)
    if (!mac.verify(payload.toByteArray(Charsets.UTF_8), tag)) {
      throw TamperedException("Signature mismatch")
    }
    return try {
      json.decodeFromString(serializer, payload)
    } catch (e: SerializationException) {
      throw TamperedException("Malformed payload")
    }
  }

  fun save(value: T) {
    file.parentFile?.mkdirs()
    val payload = json.encodeToString(serializer, value)
    val tag = Crypto.encode(mac.sign(payload.toByteArray(Charsets.UTF_8)))
    val tmp = File(file.path + ".tmp")
    tmp.writeText("$FORMAT\n$tag\n$payload")
    if (!tmp.renameTo(file)) {
      file.delete()
      if (!tmp.renameTo(file)) throw IOException("Cannot write ${file.name}")
    }
  }

  fun delete() {
    file.delete()
    File(file.path + ".tmp").delete()
  }

  companion object {
    private const val FORMAT = "samadhi-signed-v1"
  }
}

/** A [StateFlow] that can be updated by the owning component only. */
class SingleSource<T>(initial: T) {
  private val mutable = MutableStateFlow(initial)
  val value: T get() = mutable.value
  val flow: StateFlow<T> get() = mutable
  fun set(value: T) {
    mutable.value = value
  }
  fun update(transform: (T) -> T) {
    mutable.value = transform(mutable.value)
  }
}

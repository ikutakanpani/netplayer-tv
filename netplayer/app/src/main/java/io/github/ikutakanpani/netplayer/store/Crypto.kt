package io.github.ikutakanpani.netplayer.store

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * パスワードの暗号化（仕様書 8.1 節）。
 *
 * 鍵は Android Keystore の中に作る AES-256-GCM の鍵で、端末の外へも、このアプリの中へも取り出せない
 * （暗号化と復号は Keystore の側で行われる）。保存するのは暗号文だけ。
 *
 * 保存の形（後で変えない）: "v1:" ＋ Base64( IV 12 バイト ＋ 暗号文 ＋ 認証タグ 16 バイト )
 *
 * 平文のパスワードは、記録（Log）にも例外の文にも入れない。
 */
internal object Crypto {
    private const val TAG = "NetPlayer.Crypto"
    private const val PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "netplayer.credentials.v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val FORMAT = "v1:"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    /**
     * 暗号化して、保存する文字列を返す。
     *
     * 2 つのスレッドが同時に「鍵がないので作る」と、後の鍵が前の鍵を上書きして、前の鍵で作った暗号文が読めなくなる。
     * それを防ぐために、鍵に触る処理は 1 つずつ行う。
     *
     * @throws GeneralSecurityException Keystore が使えないなど、暗号化できなかったとき
     */
    @Synchronized
    @Throws(GeneralSecurityException::class)
    fun encrypt(plain: String): String {
        val bytes = plain.toByteArray(Charsets.UTF_8)
        try {
            return try {
                seal(existingKey() ?: createKey(), bytes)
            } catch (e: InvalidKeyException) {
                sealWithNewKey(bytes, e)
            } catch (e: UnrecoverableKeyException) {
                sealWithNewKey(bytes, e)
            }
        } catch (e: ProviderException) {
            // Keystore の側の失敗は、検査されない例外で出てくることがある。呼ぶ側が 1 つの型で受けられるようにそろえる
            throw GeneralSecurityException("Keystore で暗号化できなかった", e)
        }
    }

    /**
     * 鍵の登録は残っているのに、鍵として使えない場合（端末の初期化のあとにデータだけ戻した、Keystore の中身が失われた、など）。
     * その鍵で暗号化したものはどのみち読めないので、鍵を作り直す。作り直さないと、以後パスワードを保存できなくなる。
     * 前の鍵で保存してあったパスワードは復号できなくなり、[decrypt] が null を返す（利用者に入れ直してもらう）。
     */
    private fun sealWithNewKey(bytes: ByteArray, reason: Exception): String {
        Log.w(TAG, "保存用の鍵が使えないので作り直す（前に保存したパスワードは読めなくなる）", reason)
        keyStore().deleteEntry(KEY_ALIAS)
        return seal(createKey(), bytes)
    }

    /**
     * 復号する。鍵が失われた、暗号文が壊れている、形が違うなど、復号できないときは null
     * （呼ぶ側は「パスワードは保存されていない」として扱い、利用者に入れ直してもらう）。
     * 理由は記録に残す。
     */
    @Synchronized
    fun decrypt(stored: String): String? {
        if (!stored.startsWith(FORMAT)) {
            Log.w(TAG, "保存したパスワードの形が違う（知らない版）")
            return null
        }
        try {
            val raw = Base64.decode(stored.substring(FORMAT.length), Base64.NO_WRAP)
            if (raw.size < IV_BYTES + TAG_BITS / 8) {
                Log.w(TAG, "保存したパスワードが短すぎる（壊れている）")
                return null
            }
            val key = existingKey()
            if (key == null) {
                Log.w(TAG, "保存用の鍵がない（パスワードは入れ直してもらう）")
                return null
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES))
            return String(cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "保存したパスワードが Base64 として読めない", e)
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "保存したパスワードを復号できない", e)
        } catch (e: ProviderException) {
            Log.w(TAG, "Keystore で復号できない", e)
        }
        return null
    }

    private fun seal(key: SecretKey, bytes: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // IV は渡さない。Keystore の鍵は、毎回 Keystore が乱数で IV を作る（同じ IV の使い回しを、仕組みとして防ぐ）
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        if (iv == null || iv.size != IV_BYTES) {
            // 復号のときに IV を先頭の 12 バイトと決めて切り出すので、違う長さでは保存しない
            throw GeneralSecurityException("IV の長さが想定と違う: ${iv?.size}")
        }
        val cipherText = cipher.doFinal(bytes)
        return FORMAT + Base64.encodeToString(iv + cipherText, Base64.NO_WRAP)
    }

    private fun keyStore(): KeyStore {
        val store = KeyStore.getInstance(PROVIDER)
        try {
            store.load(null)
        } catch (e: IOException) {
            throw KeyStoreException("Keystore を開けなかった", e)
        }
        return store
    }

    /** 登録がなければ null。 */
    private fun existingKey(): SecretKey? = keyStore().getKey(KEY_ALIAS, null) as? SecretKey

    private fun createKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // 画面のロックや本人確認とは結び付けない（テレビの端末にはロックがなく、再生のたびに確認を求めることもできない）
                .build()
        )
        return generator.generateKey()
    }
}

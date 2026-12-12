package com.leafdrop.ai.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.leafdrop.ai.agent.AgentConfig
import com.leafdrop.ai.agent.ApiProtocol
import com.leafdrop.ai.agent.json
import com.leafdrop.ai.agent.jsonObject
import com.leafdrop.ai.agent.optNonBlank
import com.leafdrop.ai.agent.redactSecret
import com.leafdrop.ai.agent.validateConfig
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AgentConfigStore(context: Context) {
    private val file = File(context.applicationContext.filesDir, "leafdrop_state/agent_config.json")

    fun loadConfig(onCorruption: (String) -> Unit = {}): AgentConfig {
        val defaults = AgentConfig()
        if (!file.exists()) return defaults
        return try {
            val data = jsonObject(file.readText(Charsets.UTF_8))
            val config = AgentConfig(
                presetId = data.optNonBlank("presetId") ?: defaults.presetId,
                protocol = data.optNonBlank("protocol")?.let(ApiProtocol::valueOf) ?: defaults.protocol,
                baseUrl = data.optNonBlank("baseUrl") ?: defaults.baseUrl,
                model = data.optNonBlank("model") ?: defaults.model,
                temperature = data.optDouble("temperature", defaults.temperature),
                maxToolSteps = data.optInt("maxToolSteps", defaults.maxToolSteps),
                readOnly = data.optBoolean("readOnly", defaults.readOnly),
                allowLocalHttp = data.optBoolean("allowLocalHttp", defaults.allowLocalHttp),
            )
            validateConfig(config, requireKey = false)
            val ciphertext = data.optNonBlank("encryptedApiKeyB64")
            val iv = data.optNonBlank("apiKeyIvB64")
            if (ciphertext == null && iv == null) return config
            try {
                val key = decrypt(checkNotNull(ciphertext), checkNotNull(iv))
                config.copy(apiKey = key).also { validateConfig(it, requireKey = false) }
            } catch (_: Exception) {
                onCorruption(redactSecret("API Key 已失效，已清空。请在 API 设置中重新输入。", ""))
                config
            }
        } catch (_: Exception) {
            onCorruption(redactSecret("无法读取 AI 助手配置，已恢复默认设置。", ""))
            defaults
        }
    }

    @Synchronized
    fun saveConfig(config: AgentConfig) {
        validateConfig(config, requireKey = false)
        val data = json(
            "presetId" to config.presetId, "protocol" to config.protocol.name,
            "baseUrl" to config.baseUrl.trim(), "model" to config.model.trim(),
            "temperature" to config.temperature, "maxToolSteps" to config.maxToolSteps,
            "allowLocalHttp" to config.allowLocalHttp, "readOnly" to config.readOnly,
        )
        if (config.apiKey.isNotBlank()) {
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, keyStoreKey(create = true))
                val bytes = config.apiKey.trim().toByteArray(Charsets.UTF_8)
                val encrypted = try {
                    cipher.doFinal(bytes)
                } finally {
                    bytes.fill(0)
                }
                val encoder = Base64.getEncoder()
                data.put("encryptedApiKeyB64", encoder.encodeToString(encrypted))
                data.put("apiKeyIvB64", encoder.encodeToString(cipher.iv))
            } catch (_: Exception) {
                throw IOException(redactSecret("AndroidKeyStore 无法加密 API Key，设置保存失败。", config.apiKey))
            }
        }
        try {
            writeStateAtomically(file, data.toString())
        } catch (_: Exception) {
            throw IOException(redactSecret("无法写入 AI 助手配置，设置保存失败。", config.apiKey))
        }
    }

    private fun decrypt(encrypted: String, encodedIv: String): String {
        val decoder = Base64.getDecoder()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keyStoreKey(create = false), GCMParameterSpec(128, decoder.decode(encodedIv)))
        val bytes = cipher.doFinal(decoder.decode(encrypted))
        return try {
            String(bytes, Charsets.UTF_8)
        } finally {
            bytes.fill(0)
        }
    }

    private fun keyStoreKey(create: Boolean): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        check(create) { "加密密钥已失效。" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setKeySize(256)
                .build())
        }.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "leafdrop_agent_api_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

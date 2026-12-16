package io.github.hypercar.settings

import android.content.SharedPreferences
import io.github.hypercar.headunit.HeadUnitProfile
import io.github.hypercar.headunit.HeadUnitProfiles
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class SettingsEngineConfigTest {
    @Test fun independentNavigationDefaultsOffAndRespectsSavedChoicesForEverySource() {
        val prefs = SettingsStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val original = prefs.get(SettingsStore)
        var enabled: Boolean? = null
        try {
            prefs.set(SettingsStore, Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                when (method.name) {
                    "getBoolean" -> if (args[0] == "independent_navigation_audio") enabled ?: args[1] else args[1]
                    "getInt", "getString", "getStringSet" -> args[1]
                    else -> error("Unexpected preference call: ${method.name}")
                }
            })
            fun config(gateway: Boolean, system: Boolean) = JSONObject(SettingsStore.engineConfigJson(
                "127.0.0.1", 7000, "11:22:33:44:55:66", "/identity",
                headUnitProfile = HeadUnitProfiles.BMW_ID85, carWithSource = gateway, systemCarLifeSource = system,
            )).getBoolean("independent_navigation_audio")

            for ((gateway, system) in listOf(false to false, true to false, true to true)) {
                enabled = null
                assertFalse(config(gateway, system))
                enabled = true
                assertTrue(config(gateway, system))
                enabled = false
                assertFalse(config(gateway, system))
            }
        } finally {
            prefs.set(SettingsStore, original)
        }
    }

    @Test fun emitsCallAudioForEnabledSelfRenderedProjectionOnEveryProfile() {
        val prefs = SettingsStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val original = prefs.get(SettingsStore)
        try {
            val defaults = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                when (method.name) {
                    "getBoolean", "getInt", "getString", "getStringSet" -> args[1]
                    else -> error("Unexpected preference call: ${method.name}")
                }
            }
            prefs.set(SettingsStore, defaults)

            fun config(profile: HeadUnitProfile, enabled: Boolean = true, gateway: Boolean = false,
                       system: Boolean = false) = JSONObject(SettingsStore.engineConfigJson(
                "127.0.0.1", 7000, "11:22:33:44:55:66", "/identity",
                headUnitProfile = profile, carWithSource = gateway, systemCarLifeSource = system,
                selfCallAudio = enabled,
            )).optBoolean("self_call_audio")

            for (profile in HeadUnitProfiles.builtin + HeadUnitProfiles.GENERIC.copy(id = "remote_test")) {
                assertTrue(profile.id, config(profile))
                assertFalse(profile.id, config(profile, enabled = false))
                assertFalse(profile.id, config(profile, gateway = true))
                assertFalse(profile.id, config(profile, gateway = true, system = true))
            }
        } finally {
            prefs.set(SettingsStore, original)
        }
    }

    @Test fun bmwId85DefaultAndFallbackResolutionMatchNativeCanvas() {
        val prefs = SettingsStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val original = prefs.get(SettingsStore)
        val stored = mutableMapOf<String, Any>()
        try {
            prefs.set(SettingsStore, Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                when (method.name) {
                    "contains" -> stored.containsKey(args[0] as String)
                    "getInt" -> (stored[args[0] as String] as? Int) ?: args[1]
                    "getString" -> (stored[args[0] as String] as? String) ?: args[1]
                    "getBoolean", "getStringSet" -> args[1]
                    else -> error("Unexpected preference call: ${method.name}")
                }
            })
            assertEquals(2736 to 800, SettingsStore.defaultVideoSize(HeadUnitProfiles.BMW_ID85.id))
            assertEquals(1920 to 1080, SettingsStore.defaultVideoSize(HeadUnitProfiles.GENERIC.id))
            assertFalse(SettingsStore.hasCustomVideoSize)
            assertEquals(2736 to 800, SettingsStore.effectiveFallbackVideoSize)

            val bmwJson = JSONObject(SettingsStore.engineConfigJson(
                "127.0.0.1", 7000, "11:22:33:44:55:66", "/identity",
                headUnitProfile = HeadUnitProfiles.BMW_ID85, carWithSource = true,
            ))
            assertEquals(2736, bmwJson.getInt("width"))
            assertEquals(800, bmwJson.getInt("height"))
            assertEquals(60, bmwJson.getInt("fps"))
            assertEquals(2736, bmwJson.getInt("touch_display_w"))
            assertEquals(800, bmwJson.getInt("touch_display_h"))
            assertTrue(bmwJson.getBoolean("software_aac_encoder"))
            assertFalse(bmwJson.has("mixed_nav_media_pct"))
            assertFalse(bmwJson.has("mixed_nav_voice_pct"))

            val genericJson = JSONObject(SettingsStore.engineConfigJson(
                "127.0.0.1", 7000, "11:22:33:44:55:66", "/identity",
                headUnitProfile = HeadUnitProfiles.GENERIC, carWithSource = true,
            ))
            assertEquals(1920, genericJson.getInt("width"))
            assertEquals(1080, genericJson.getInt("height"))
            assertEquals(30, genericJson.getInt("fps"))

            // Single-dimension override keeps BMW M2 height default (800) instead of generic 1080.
            stored["video_width"] = 2560
            assertTrue(SettingsStore.hasCustomVideoSize)
            assertEquals(2560 to 800, SettingsStore.effectiveFallbackVideoSize)

            // Explicit manual 1920x1080 stays distinct from untouched default.
            stored["video_width"] = 1920
            stored["video_height"] = 1080
            assertTrue(SettingsStore.hasCustomVideoSize)
            assertEquals(1920 to 1080, SettingsStore.effectiveFallbackVideoSize)
        } finally {
            prefs.set(SettingsStore, original)
        }
    }
}

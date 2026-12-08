package yomu.update

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class YomuUpdaterTest {

    private fun release(tag: String, vararg assets: String) = """
        {"tag_name":"$tag","draft":false,"assets":[${assets.joinToString(",") {
        """{"name":"$it","size":10,"browser_download_url":"https://dl/$it"}"""
    }}]}
    """.trimIndent()

    @Test
    fun `picks the newest android build for the device's processor`() {
        val text = "[" + listOf(
            release("v1.4", "Yomu.ipa"),
            release("android-v400", "yomu-arm64-v8a.apk"),
            release("android-v512", "yomu-arm64-v8a.apk", "yomu-x86_64.apk"),
        ).joinToString(",") + "]"

        val newest = YomuUpdater.newestRelease(text, listOf("arm64-v8a"))

        assertEquals(512L, newest?.versionCode)
        assertEquals("https://dl/yomu-arm64-v8a.apk", newest?.apkUrl)
    }

    @Test
    fun `ignores releases without an apk this device can run`() {
        val text = "[" + release("android-v600", "yomu-x86_64.apk") + "]"

        assertNull(YomuUpdater.newestRelease(text, listOf("arm64-v8a")))
    }

    @Test
    fun `selects the 32 bit ARM asset or universal fallback`() {
        val text = "[" + listOf(
            release("android-v700", "yomu-arm64-v8a.apk", "yomu-armeabi-v7a.apk", "yomu-universal.apk"),
            release("android-v701", "yomu-arm64-v8a.apk", "yomu-universal.apk"),
        ).joinToString(",") + "]"
        assertEquals("https://dl/yomu-universal.apk", YomuUpdater.newestRelease(text, listOf("armeabi-v7a"))?.apkUrl)
        assertEquals(
            "https://dl/yomu-armeabi-v7a.apk",
            YomuUpdater.newestRelease(
                "[" + release("android-v700", "yomu-arm64-v8a.apk", "yomu-armeabi-v7a.apk") + "]",
                listOf("armeabi-v7a"),
            )?.apkUrl,
        )
    }
}

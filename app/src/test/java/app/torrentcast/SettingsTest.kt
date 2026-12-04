package app.torrentcast

import app.torrentcast.data.Settings
import app.torrentcast.data.SettingsStore
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun whatIsSetHoldsAtOnceAndIsWrittenDown() {
        val file = File(folder.root, "settings.json")
        val store = SettingsStore(file)
        store.update { it.copy(device = "192.168.1.20", deviceName = "TV", kodiPassword = "p:ä ss", kodiFor = "192.168.1.20", keepDays = 0) }
        assertEquals("192.168.1.20", store.value.device)
        store.update { it.copy(askedNotifications = true) }
        store.flush()
        assertEquals(store.value, SettingsStore(file).value)
        assertFalse("nothing is left of the writing", File(file.path + ".tmp").exists())
    }

    @Test
    fun aFileChangedByHandIsNotTrusted() {
        val raw = Settings().toJson()
            .put("device", "8.8.8.8").put("own_address", "example.org").put("kodi_for", "1.2.3.4")
            .put("device_name", "a\nb\u202Ec" + "x".repeat(500)).put("mac", "not one")
            .put("tv_stereo_aac", JSONArray(listOf("192.168.1.20", "8.8.8.8", 7)))
            .put("subtitle_language", "../../x").put("keep_days", 100_000).put("without_vpn", "sure")
            .put("kodi_password", "p".repeat(5000))
        val settings = Settings.fromJson(raw)
        assertEquals("a TV is at an address of a home network", "", settings.device)
        assertEquals("", settings.ownAddress)
        assertEquals("", settings.kodiFor)
        assertTrue(settings.deviceName, settings.deviceName.startsWith("a bc") && settings.deviceName.length == 80)
        assertEquals("", settings.mac)
        assertEquals(listOf("192.168.1.20"), settings.tvStereoAac)
        assertEquals("eng", settings.subtitleLanguage)
        assertEquals("a number of days that cannot be right deletes nothing", 0, settings.keepDays)
        assertEquals("one that is not there is the usual number", 5, Settings.fromJson(JSONObject()).keepDays)
        assertEquals(0, Settings.fromJson(JSONObject().put("keep_days", "many")).keepDays)
        assertEquals(30, Settings.fromJson(JSONObject().put("keep_days", 30)).keepDays)
        assertEquals("ask", settings.withoutVpn)
        assertEquals(Settings.MAX_SECRET, settings.kodiPassword.length)
    }

    @Test
    fun kodisPasswordIsForTheTvItWasEnteredFor() {
        val settings = Settings(device = "192.168.1.20", kodiPassword = "secret", kodiFor = "192.168.1.20")
        assertTrue(settings.kodiKnown)
        assertFalse(settings.copy(device = "192.168.1.30").kodiKnown)
        assertFalse("one that was kept before it said which TV it is for", Settings.fromJson(settings.toJson().put("kodi_for", "")).kodiKnown)
    }

    @Test
    fun aDamagedFileIsSetAsideAndTheSettingsStartAfresh() {
        val file = File(folder.root, "settings.json")
        file.writeText("{ not json")
        val store = SettingsStore(file)
        // What had been chosen is not known: downloads are then kept, not removed after the usual days.
        assertTrue(store.startedAfresh)
        assertEquals(Settings(keepDays = 0), store.value)
        assertTrue(File(file.path + ".damaged").exists())
        // And that holds at the next start too: it is written down at once.
        store.flush()
        val next = SettingsStore(file)
        assertFalse(next.startedAfresh)
        assertEquals(0, next.value.keepDays)
        // Where there never was a file, nothing was lost.
        val first = SettingsStore(File(folder.root, "new.json"))
        assertFalse(first.startedAfresh)
        assertEquals(5, first.value.keepDays)
    }

    @Test
    fun settingsThatCouldNotBeWrittenDownAreSaidAndHoldForThisRun() {
        // Where the settings' folder should be there is a file: nothing can be written there.
        val taken = File(folder.root, "taken").apply { writeText("x") }
        val store = SettingsStore(File(taken, "settings.json"))
        val failures = CopyOnWriteArrayList<Exception>()
        store.onFailure = { failures += it }
        store.update { it.copy(keepDays = 9) }
        store.flush()
        assertEquals(9, store.value.keepDays)
        assertEquals(1, failures.size)
    }
}

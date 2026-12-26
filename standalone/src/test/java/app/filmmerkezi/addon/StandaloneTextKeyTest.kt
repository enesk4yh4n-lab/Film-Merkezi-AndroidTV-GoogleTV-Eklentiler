package app.filmmerkezi.addon

import app.filmmerkezi.addon.runtime.core.TextKey
import org.junit.Assert.assertEquals
import org.junit.Test

class StandaloneTextKeyTest {
    @Test fun relocatedAdapterKeepsTurkishCharactersAndWatchSuffixRules() {
        assertEquals("istanbul isik sis igdir",TextKey.fold("İstanbul Işık ŞİŞ IĞDIR"))
        assertEquals("Film",TextKey.title("Film türkçe dublaj izle"))
        assertEquals("Film",TextKey.title("Film türkçe altyazılı izle"))
    }
}

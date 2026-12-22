package dev.freefall.android.core

import org.junit.Assert.assertEquals
import org.junit.Test

class AppNamesTest {
    private val phone = listOf(
        "Samsung Internet", "Chrome", "Gallery", "WhatsApp", "WhatsApp Business", "YouTube", "YouTube Music", "Maps", "Messages",
        "Phone", "Swiggy: Food Delivery", "Play Store", "My Files", "Settings", "Clock", "X", "Google", "Google Photos", "Camera",
    )

    private fun opens(name: String, label: String?) =
        assertEquals(name, label, phone.getOrNull(AppNames.match(name, phone)))

    @Test fun namesAsTheLauncherWritesThem() {
        opens("Chrome", "Chrome"); opens("youtube", "YouTube"); opens("WhatsApp", "WhatsApp"); opens("x", "X")
    }

    @Test fun namesAsPeopleSayThem() {
        opens("whats app", "WhatsApp"); opens("You Tube", "YouTube"); opens("google chrome", "Chrome")
        opens("browser", "Chrome"); opens("the browser", "Chrome"); opens("gallery app", "Gallery")
        opens("photos", "Gallery"); opens("play store", "Play Store"); opens("swiggy", "Swiggy: Food Delivery")
        opens("the camera app", "Camera"); opens("file manager", "My Files"); opens("twitter", "X")
        opens("internet", "Chrome"); opens("samsung gallery", "Gallery"); opens("alarm", "Clock")
    }

    @Test fun nothingLikeItOpensNothing() {
        opens("Zomato", null); opens("", null); opens("the", null); opens("banking", null)
    }
}

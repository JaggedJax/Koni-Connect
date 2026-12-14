package com.wswapps.koniconnect.camera

import com.wswapps.koniconnect.R
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class ErrorMessagesTest {
    @Test fun wifiTimeoutSuggestsRestartAndUnpluggingUsb() {
        val tips = troubleshootingTips(SocketTimeoutException("Read timed out"), usb = false)
        assertTrue(R.string.tip_restart_camera in tips)
        assertTrue(R.string.tip_unplug_usb in tips)
        assertFalse(R.string.tip_usb_mode in tips)
    }

    @Test fun usbFailureSuggestsRestartModeAndCable() {
        val tips = troubleshootingTips(IOException("USB write failed (0/16 bytes sent, 10001 ms)"), usb = true)
        assertTrue(R.string.tip_restart_camera in tips)
        assertTrue(R.string.tip_usb_mode in tips)
        assertTrue(R.string.tip_usb_cable in tips)
        assertFalse(R.string.tip_unplug_usb in tips)
    }

    @Test fun usbTimeoutUsesUsbTipsEvenForGenericWording() {
        assertTrue(R.string.tip_usb_mode in troubleshootingTips(SocketTimeoutException(), usb = true))
    }

    @Test fun wifiJoinFailureSuggestsWifiSteps() {
        val tips = troubleshootingTips(CameraNetworkException(NetworkFailure.JoinFailed, "x"), usb = false)
        assertTrue(R.string.tip_wifi_enabled in tips)
        assertTrue(R.string.tip_unplug_usb in tips)
    }

    @Test fun unpluggedSuggestsCheckingTheCable() {
        assertEquals(R.string.tip_check_cable, troubleshootingTips(UsbUnpluggedException(null), usb = true).first())
    }

    @Test fun permissionTipsOnlyForUsb() {
        assertEquals(listOf(R.string.tip_replug_usb), troubleshootingTips(SecurityException("denied"), usb = true))
        assertTrue(troubleshootingTips(SecurityException("denied"), usb = false).isEmpty())
    }

    @Test fun noTipsWhenTheMessageIsSelfExplanatory() {
        assertTrue(troubleshootingTips(IOException("No space left on device"), usb = false).isEmpty())
    }
}

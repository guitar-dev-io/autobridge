package dev.autobridge.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallerSourceTest {
    @Test
    fun playStoreInstallerIsTrusted() {
        assertTrue(InstallerSource.isTrusted("com.android.vending"))
    }

    @Test
    fun otherInstallersAreNotTrusted() {
        assertFalse(InstallerSource.isTrusted(null))
        assertFalse(InstallerSource.isTrusted("com.google.android.packageinstaller"))
        assertFalse(InstallerSource.isTrusted("com.android.shell"))
    }

    @Test
    fun installCommandSetsPlayStoreSourceInPlace() {
        assertEquals(
            listOf("pm", "install", "-i", "com.android.vending", "-r", "/data/app/base.apk"),
            InstallerSource.installWithPlayStoreSourceCommand("/data/app/base.apk")
        )
    }

    @Test
    fun readInstallerCommandUsesListPackages() {
        assertEquals(
            listOf("pm", "list", "packages", "-i", "dev.autobridge"),
            InstallerSource.readInstallerCommand("dev.autobridge")
        )
    }

    @Test
    fun parsesRecordedInstaller() {
        assertEquals(
            "com.android.vending",
            InstallerSource.parseInstaller("package:dev.autobridge  installer=com.android.vending")
        )
    }

    @Test
    fun treatsLiteralNullAsNoInstaller() {
        assertNull(InstallerSource.parseInstaller("package:dev.autobridge  installer=null"))
    }

    @Test
    fun missingInstallerTokenIsNull() {
        assertNull(InstallerSource.parseInstaller("package:dev.autobridge"))
        assertNull(InstallerSource.parseInstaller(""))
        assertNull(InstallerSource.parseInstaller(null))
    }

    @Test
    fun picksInstallerFromTheMatchingLine() {
        val output = """
            package:dev.autobridge  installer=com.android.vending
        """.trimIndent()
        assertEquals("com.android.vending", InstallerSource.parseInstaller(output))
    }

    @Test
    fun reinstallScriptQuotesPathsAndReopensOnlyOnSuccess() {
        assertEquals(
            "trap '' HUP PIPE; out=\$(pm install -i com.android.vending -r '/data/app/~~a==/b/base.apk' 2>&1); " +
                "case \"\$out\" in *Success*) am start -n 'dev.autobridge/dev.autobridge.MainActivity' >/dev/null 2>&1;; esac; " +
                "echo \"\$out\"",
            InstallerSource.reinstallAndReopenScript("/data/app/~~a==/b/base.apk", "dev.autobridge/dev.autobridge.MainActivity")
        )
    }

    @Test
    fun recognisesTheUsbInstallRefusal() {
        assertTrue(InstallerSource.isBlockedByUsbInstallSetting("Failure [INSTALL_FAILED_USER_RESTRICTED: Install canceled by user]"))
        assertFalse(InstallerSource.isBlockedByUsbInstallSetting("Failure [INSTALL_FAILED_INVALID_APK]"))
    }
}

package com.autocast.player.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File

object UnknownAutoHelper {

    const val PACKAGE_NAME = "com.mag.unknownauto"
    const val PLAY_STORE_PACKAGE = "com.android.vending"
    const val RELEASES_URL = "https://github.com/GitMag/UnknownAuto/releases/latest"
    const val SHIZUKU_GUIDE_URL = "https://github.com/GitMag/UnknownAuto#set-up-shizuku-once"

    data class InstallAttribution(
        val installingPackage: String?,
        val initiatingPackage: String?,
        val isPlayAttributed: Boolean
    )

    fun getInstallAttribution(context: Context): InstallAttribution {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val info = context.packageManager.getInstallSourceInfo(context.packageName)
                val installing = info.installingPackageName
                val initiating = info.initiatingPackageName
                InstallAttribution(
                    installingPackage = installing,
                    initiatingPackage = initiating,
                    isPlayAttributed = installing == PLAY_STORE_PACKAGE || initiating == PLAY_STORE_PACKAGE
                )
            } else {
                @Suppress("DEPRECATION")
                val installer = context.packageManager.getInstallerPackageName(context.packageName)
                InstallAttribution(
                    installingPackage = installer,
                    initiatingPackage = installer,
                    isPlayAttributed = installer == PLAY_STORE_PACKAGE
                )
            }
        }.getOrElse {
            InstallAttribution(
                installingPackage = null,
                initiatingPackage = null,
                isPlayAttributed = false
            )
        }
    }

    fun isUnknownAutoInstalled(context: Context): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    PACKAGE_NAME,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(PACKAGE_NAME, 0)
            }
            true
        }.getOrDefault(false)
    }

    fun launchWithUnknownAuto(context: Context, apkFile: File): Boolean {
        if (!isUnknownAutoInstalled(context)) return false
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            launchWithUnknownAuto(context, uri)
        }.getOrDefault(false)
    }

    fun launchWithUnknownAuto(context: Context, apkUri: Uri): Boolean {
        if (!isUnknownAutoInstalled(context)) return false
        return runCatching {
            runCatching {
                context.grantUriPermission(
                    PACKAGE_NAME,
                    apkUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                setPackage(PACKAGE_NAME)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openUnknownAuto(context: Context): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(PACKAGE_NAME) ?: return false
        return runCatching {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
    }

    fun openReleasesPage(context: Context) {
        openUrl(context, RELEASES_URL)
    }

    fun openShizukuGuide(context: Context) {
        openUrl(context, SHIZUKU_GUIDE_URL)
    }

    private fun openUrl(context: Context, url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}

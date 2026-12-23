/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 *
 *  Modified on 2026-12-23 in a fork: file name suffix for dialer messages, number instead of a missing caller name.
 */

package com.kitsumed.shizucallrecorder.utils

import android.content.Context
import android.content.pm.PackageManager
import android.icu.text.SimpleDateFormat
import androidx.annotation.StringRes
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.data.call.CallDirection
import com.kitsumed.shizucallrecorder.data.call.EnrichedCallData
import com.kitsumed.shizucallrecorder.data.recording.RecordingCodec
import com.kitsumed.shizucallrecorder.services.callDetection.CallDetectionMode
import com.kitsumed.shizucallrecorder.system.storage.SafHelper
import java.util.Date
import java.util.Locale

object RecordingFileNameFormatter {
    /**
     * Sanitize file name to remove sub-folder ([SafHelper.PATH_SEPARATOR]) characters.
     */
    private fun sanitizeFileNamePart(value: String): String = value.replace(SafHelper.PATH_SEPARATOR, '_').trim()

    /**
     * Represents the supported placeholders that can be used in the file name template.
     * Binds the literal tag used in formatting to a localized description for the UI.
     * @param tag The literal placeholder string that will be replaced in the template (e.g., "{date}").
     * @param descriptionResId The string resource ID for the description of this placeholder
     * @param supportedModes The set of CallDetectionModes in which this placeholder can be used/may be expected to work.
     */
    enum class FileNamePlaceholder(val tag: String, @param:StringRes val descriptionResId: Int, val supportedModes: Set<CallDetectionMode>)  {
        DATE("{date}", R.string.placeholder_date_desc, setOf(CallDetectionMode.PhoneState, CallDetectionMode.InCallService, CallDetectionMode.NotificationListener)),
        DATE_YEAR("{date:year}", R.string.placeholder_date_year_desc, setOf(CallDetectionMode.PhoneState, CallDetectionMode.InCallService, CallDetectionMode.NotificationListener)),
        DATE_MONTH("{date:month}", R.string.placeholder_date_month_desc, setOf(CallDetectionMode.PhoneState, CallDetectionMode.InCallService, CallDetectionMode.NotificationListener)),
        DATE_DAY("{date:day}", R.string.placeholder_date_day_desc, setOf(CallDetectionMode.PhoneState, CallDetectionMode.InCallService, CallDetectionMode.NotificationListener)),
        DATE_HOURS("{date:hours}", R.string.placeholder_date_hours_desc, setOf(CallDetectionMode.PhoneState, CallDetectionMode.InCallService, CallDetectionMode.NotificationListener)),
        DATE_MINUTES("{date:minutes}", R.string.placeholder_date_minutes_desc, setOf(CallDetectionMode.PhoneState, CallDetectionMode.InCallService, CallDetectionMode.NotificationListener)),
        DATE_SECONDS("{date:seconds}", R.string.placeholder_date_seconds_desc, setOf(CallDetectionMode.PhoneState, CallDetectionMode.InCallService, CallDetectionMode.NotificationListener)),
        DIRECTION("{direction}", R.string.placeholder_direction_desc, setOf(CallDetectionMode.PhoneState, CallDetectionMode.InCallService, CallDetectionMode.NotificationListener)),
        PHONE_NUMBER("{phone_number}", R.string.placeholder_phone_number_desc, setOf(CallDetectionMode.PhoneState, CallDetectionMode.InCallService, CallDetectionMode.NotificationListener)),
        CALLER_NAME("{caller_name}", R.string.placeholder_caller_name_desc, setOf(CallDetectionMode.PhoneState, CallDetectionMode.InCallService, CallDetectionMode.NotificationListener)),
        CROSS_COUNTRY("{cross_country}", R.string.placeholder_cross_country_desc,setOf(CallDetectionMode.PhoneState, CallDetectionMode.InCallService, CallDetectionMode.NotificationListener)),
        PACKAGE_NAME("{package_name}", R.string.placeholder_package_name_desc, setOf(CallDetectionMode.InCallService, CallDetectionMode.NotificationListener)),
        SIM_SLOT_INDEX("{sim_slot}", R.string.placeholder_sim_slot_index_desc, setOf(CallDetectionMode.PhoneState, CallDetectionMode.InCallService, CallDetectionMode.NotificationListener))
    }

    /**
     * Formats a filename based on the user defined string template and the recording metadata and audio codec.
     * Supported placeholders: [FileNamePlaceholder]
     *
     * @param context The context needed to resolve contacts and read preferences.
     * @param metadata Defines the main properties (direction, phone number, cross country).
     * @param codec The selected ScrcpyAudioCodec used to determine the file extension.
     * @param customFormat An optional custom format string to use instead of the one from preferences. Useful for testing or one-off formatting without changing user settings.
     * @return A filesystem-safe filename string.
     */
    fun formatFileName(
        context: Context,
        metadata: EnrichedCallData,
        codec: RecordingCodec,
        customFormat: String? = null
    ): String {
        val template = customFormat ?: AppPreferences(context).getFileNameTemplate()

        // Capture a single instant so that {date} and the granular {date:...} sub-fields all describe the same moment.
        val now = Date()
        val dateStr = SimpleDateFormat("yyyyMMdd_HHmmss.SSSZ", Locale.CANADA).format(now)
        val dateYearStr = SimpleDateFormat("yyyy", Locale.CANADA).format(now)
        val dateMonthStr = SimpleDateFormat("MM", Locale.CANADA).format(now)
        val dateDayStr = SimpleDateFormat("dd", Locale.CANADA).format(now)
        val dateHoursStr = SimpleDateFormat("HH", Locale.CANADA).format(now)
        val dateMinutesStr = SimpleDateFormat("mm", Locale.CANADA).format(now)
        val dateSecondsStr = SimpleDateFormat("ss", Locale.CANADA).format(now)

        val directionStr = when (metadata.direction) {
            CallDirection.INCOMING -> "in"
            CallDirection.OUTGOING -> "out"
        }

        val phoneStr = sanitizeFileNamePart(metadata.getBestNumber())
        // FORK: without a name this is the phone number, so {caller_name} alone is enough to tell calls apart.
        // Some call detection modes deliver the number as the name, that counts as no name too.
        val callerName = metadata.callerName?.takeUnless { name -> name.all { it.isDigit() || it in "+()-/. " } }
        val callerNameStr = sanitizeFileNamePart(callerName ?: metadata.getBestNumber())

        val packageName = if (metadata.packageName.isNullOrBlank())
        {
            "" // If package name is not available, return empty string.
        } else
        {
            sanitizeFileNamePart(getAppName(context, metadata.packageName))
        }

        // When SIM slot is valid, add one so we start at index 1. If invalid, return raw value (probably negative)
        val simSlotIndexStr = if (metadata.simSlotIndex >= 0) (metadata.simSlotIndex + 1).toString() else metadata.simSlotIndex.toString()

        val baseName = template
            .replace(FileNamePlaceholder.DATE_YEAR.tag, dateYearStr)
            .replace(FileNamePlaceholder.DATE_MONTH.tag, dateMonthStr)
            .replace(FileNamePlaceholder.DATE_DAY.tag, dateDayStr)
            .replace(FileNamePlaceholder.DATE_HOURS.tag, dateHoursStr)
            .replace(FileNamePlaceholder.DATE_MINUTES.tag, dateMinutesStr)
            .replace(FileNamePlaceholder.DATE_SECONDS.tag, dateSecondsStr)
            .replace(FileNamePlaceholder.DATE.tag, dateStr)
            .replace(FileNamePlaceholder.DIRECTION.tag, directionStr)
            .replace(FileNamePlaceholder.PHONE_NUMBER.tag, phoneStr)
            .replace(FileNamePlaceholder.CALLER_NAME.tag, callerNameStr)
            .replace(FileNamePlaceholder.CROSS_COUNTRY.tag, metadata.isCrossCountry.toString())
            .replace(FileNamePlaceholder.PACKAGE_NAME.tag, packageName)
            .replace(FileNamePlaceholder.SIM_SLOT_INDEX.tag, simSlotIndexStr)

        AppLogger.v( "Formatted base filename: '$baseName' with template '$template'")
        // FORK: make messages taken by the dialer easy to find, whatever the template looks like.
        val messageSuffix = if (metadata.isDialerMessage) "_" + context.getString(R.string.recording_message_file_suffix) else ""
        return "$baseName$messageSuffix${codec.containerExtension}"
    }

    /**
     * Attempts to resolve the user-friendly app name from a package name. If resolution fails, it falls back to returning the package name itself.
     */
    private fun getAppName(context: Context, packageName: String): String {
        val pm = context.packageManager
        return try {
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            AppLogger.w( "Could not resolve app name for package '$packageName', got NameNotFoundException (privacy restriction?). Returning package name as fallback.")
            // Fallback: return the package name itself
            packageName
        }
    }
}

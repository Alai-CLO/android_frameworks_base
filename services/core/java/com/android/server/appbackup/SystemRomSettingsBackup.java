/*
 * Copyright (C) 2026 Alai CLO
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.appbackup;

import static com.android.server.appbackup.SwiftBackupArchive.require;

import android.app.ActivityManager;
import android.app.WallpaperManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.om.IOverlayManager;
import android.content.om.OverlayInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import android.os.SELinux;
import android.os.ServiceManager;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Slog;

import com.android.server.pm.Installer;
import com.android.server.pm.Installer.InstallerException;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Self-contained backup and restore engine for Alai CLO settings, toggles,
 * overlays, wallpapers, LockStyles assets and SystemUI/Settings preferences.
 */
final class SystemRomSettingsBackup {
    private static final String TAG = "SystemRomSettingsBackup";
    private static final int SCHEMA_VERSION = 1;
    private static final int MAX_KEY_LENGTH = 256;
    private static final int MAX_VALUE_LENGTH = 1 << 19;
    private static final long MAX_FILE_BYTES = SystemDataArchive.MAX_BLOB;

    private static final String TABLE_SYSTEM = "system";
    private static final String TABLE_SECURE = "secure";
    private static final String TABLE_GLOBAL = "global";

    private static final String SCOPE_SETTINGS_CE = "settings_ce";
    private static final String SCOPE_APP_CE = "app_ce";
    private static final String SCOPE_SDCARD_LUNARIS = "sdcard_lunaris";

    private static final String PKG_SETTINGS = "com.android.settings";
    private static final String PKG_LOCKSTYLES = "org.lunaris.lockstyles";
    private static final String PKG_SYSTEMUI = "com.android.systemui";

    private static final Set<String> SETTINGS_ALLOWED_EXACT = Set.of(
            "shared_prefs/dozesettingsfragment.xml",
            "shared_prefs/video_wallpaper_prefs.xml"
    );
    private static final List<String> SETTINGS_ALLOWED_PREFIXES = List.of(
            "files/video_wallpapers/"
    );

    private static final Set<String> LOCKSTYLES_ALLOWED_EXACT = Set.of(
            "shared_prefs/clock_maker.xml",
            "shared_prefs/wallpaper_gallery.xml"
    );
    private static final List<String> LOCKSTYLES_ALLOWED_PREFIXES = List.of(
            "files/clock_images/"
    );

    private static final Set<String> SYSTEMUI_ALLOWED_EXACT = Set.of(
            "shared_prefs/quick_affordance_selections.xml",
            "shared_prefs/quick_settings_prefs.xml"
    );

    private static final Set<String> WALLPAPER_PROPS = Set.of(
            "persist.sys.wallpaper.blur_enabled",
            "persist.sys.wallpaper.blur_type",
            "persist.sys.wallpaper.effect_type",
            "persist.sys.wallpaper.effect_target",
            "persist.sys.wallpaper.saturation_level",
            "persist.sys.wallpaper.pixelation_size",
            "persist.sys.wallpaper.vignette_intensity",
            "persist.sys.wallpaper.posterize_levels",
            "persist.sys.wallpaper.dim_enabled",
            "persist.sys.wallpaper.dim_level"
    );

    private static final Set<String> CUSTOM_IMAGE_KEYS = Set.of(
            "status_bar_file_header_image",
            "status_bar_custom_header_image",
            "depth_wallpaper_subject_image_uri",
            "status_bar_logo_custom_image_uri"
    );

    private static final Set<String> IMAGE_EXTENSIONS = Set.of(
            "png", "jpg", "jpeg", "webp", "gif", "bmp"
    );

    private static final String RESTORED_ASSETS_DIR = "Lunaris-OS/restored_assets";

    private static final Set<String> ALLOWLIST_EXACT = Set.of(
            "bluetooth_show_battery",
            "wifi_standard_icon"
    );

    // Customization keys that default to unset/null and must be cleared if absent from a backup.
    private static final Set<String> CUSTOMIZATION_KEY_EXACT = Set.of(
            "adaptive_playback_enabled",
            "advanced_reboot",
            "ambient_show_settings_icons",
            "anbi_enabled",
            "batterybar",
            "bluetooth_show_battery",
            "compose_homepage_style",
            "compose_volume_style",
            "custom_notif_scrim_color",
            "custom_notif_scrim_color_enabled",
            "custom_shade_color",
            "custom_shade_color_enabled",
            "dialog_blur_enabled",
            "dialog_bounce_enabled",
            "disable_flash_on_call",
            "disable_usb_popup",
            "display_density_forced",
            "dual_target_tile_style",
            "edgego_enabled",
            "empty_shade_messages",
            "enable_lockscreen_quick_settings",
            "enable_ripple_effect",
            "file_dock_enabled",
            "fp_error_vibrate",
            "fp_success_vibrate",
            "freeform_backend",
            "hide_screen_capture_status",
            "hide_status_bar_in_screenshot",
            "hybrid_rendering_enabled",
            "icon_blacklist",
            "kg_user_switcher_enabled",
            "less_boring_heads_up",
            "link_cleaner_enabled",
            "notification_scrim_alpha",
            "oneui_collapsing_toolbar",
            "package_installer_style",
            "parallel_space_enabled",
            "pi_photos",
            "pi_snapchat",
            "play_store_detach",
            "pm_downgrade",
            "power_off_verify",
            "pulse_on_new_tracks",
            "sensor_block",
            "separate_app_sound",
            "shade_scrim_alpha",
            "shake_gestures_enabled",
            "show_volume_percentage",
            "single_qs_tone_enabled",
            "smart_pixel_enable",
            "smart_pixels_pattern",
            "smart_pixels_shift_timeout",
            "theme_customization_overlay_packages",
            "tint_statusbar_icons_with_accent",
            "toast_blur_enabled",
            "unlimit_screenrecord_fps",
            "volume_dialog_type",
            "wifi_standard_icon"
    );

    private static final String[] CUSTOMIZATION_KEY_PREFIXES = {
            "alai_",
            "android.theme.customization.",
            "anti_peep_",
            "ax_",
            "battery_light_",
            "batterybar_",
            "charging_animation_",
            "charging_arc_",
            "charging_color_",
            "charging_glow_",
            "charging_image_",
            "charging_ripple_",
            "charging_show_",
            "custom_gradient_",
            "custom_widgets",
            "cutout_progress_",
            "depth_wallpaper_",
            "double_tap_sleep_",
            "doze_always_",
            "doze_brightness_",
            "doze_fp_",
            "doze_gesture_",
            "doze_handwave_",
            "doze_peek_",
            "doze_pick_",
            "doze_pocket_",
            "doze_tilt_",
            "doze_wallpaper_",
            "edge_aurora_",
            "edge_light_",
            "enable_camera_privacy_",
            "enable_location_privacy_",
            "enable_projection_privacy_",
            "heads_up_",
            "keyguard_affordance_",
            "keyguard_scrim_",
            "lock_screen_",
            "lockscreen_",
            "ls_lock_",
            "ls_media_",
            "lunaris_",
            "media_player_",
            "media_squiggle_",
            "media_waveform_",
            "network_speed_",
            "notification_bg_",
            "notification_guts_",
            "notification_icons_",
            "notification_light_",
            "notification_row_",
            "notification_use_",
            "nowplaying_",
            "pop_up_",
            "power_menu_",
            "pulse_bar_",
            "pulse_bass_",
            "pulse_brightness_",
            "pulse_capture_",
            "pulse_color_",
            "pulse_custom_",
            "pulse_height_",
            "pulse_renderer_",
            "pulse_rounded_",
            "pulse_show_",
            "qqs_",
            "qs_",
            "spoof_",
            "status_bar_",
            "statusbar_",
            "udfps_anim",
            "udfps_icon",
            "volume_panel_",
            "volume_slider_",
            "wallpaper_zoom_",
            "block_wallpaper_"
    };

    private static final String[] CUSTOMIZATION_OVERLAY_PREFIXES = {
            "co.aospa.theme.",
            "com.android.overlay.navbar",
            "com.android.settingslib.smileswitch",
            "com.android.system.navbar",
            "com.android.system.qs",
            "com.android.system.theme",
            "com.android.system.volume",
            "com.android.systemui.battery",
            "com.android.systemui.charging_animation",
            "com.android.systemui.clocks",
            "com.android.systemui.hide",
            "com.android.systemui.smartspace_offset",
            "com.android.theme."
    };

    // Keys that must never overwrite a clean-flash device state.
    private static final Set<String> DENYLIST_EXACT = Set.of(
            "android_id",
            "device_provisioned",
            "user_setup_complete",
            "user_setup_personalization_state",
            "tv_user_setup_complete",
            "boot_count",
            "adb_enabled",
            "adb_wifi_enabled",
            "development_settings_enabled",
            "install_non_market_apps",
            "bluetooth_address",
            "bluetooth_name",
            "device_name",
            "wifi_on",
            "airplane_mode_on",
            "mobile_data",
            "auto_time",
            "auto_time_zone",
            "enabled_input_methods",
            "default_input_method",
            "selected_input_method_subtype",
            "accessibility_enabled",
            "enabled_accessibility_services",
            "backup_enabled",
            "backup_transport",
            "backup_local_transport_parameters",
            "lock_pattern_autolock",
            "lock_pattern_visible_pattern",
            "lockscreen_power_button_instantly_locks",
            "lockscreen_biometric_weak_fallback",
            "sms_default_application",
            "dialer_default_application",
            "assistant",
            "voice_interaction_service",
            "voice_recognition_service",
            "secure_frp_mode",
            "location_mode",
            "location_providers_allowed",
            "packages_to_clear_data_before_full_restore",
            "network_watchlist_last_report_time",
            "zen_mode",
            "zen_mode_config_etag",
            "zen_mode_ringer_level",
            "download_manager_max_bytes_over_mobile",
            "download_manager_recommended_max_bytes_over_mobile",
            "subscription_mode",
            "multi_sim_voice_call",
            "multi_sim_data_call",
            "multi_sim_sms",
            "airplane_mode_radios",
            "airplane_mode_toggleable_radios",
            "assisted_gps_enabled",
            "verifier_verify_adb_installs",
            "package_verifier_enable",
            "upload_apk_enable",
            "stay_on_while_plugged_in",
            "usb_mass_storage_enabled",
            "boot_time_on_reboot",
            "last_setup_shown",
            "setup_wizard_has_run",
            "sys_uidcpupower",
            "anomaly_config",
            "anomaly_config_version",
            "phenotypes_boot_count",
            "sqlite_compatibility_wal_flags",
            "global_http_proxy_host",
            "global_http_proxy_port",
            "http_proxy",
            "private_dns_mode",
            "private_dns_specifier",
            "netstats_uid_bucket_duration",
            "device_config_sync_disabled",
            "low_power",
            "low_power_sticky",
            "low_power_trigger_level",
            "media_controls_resume"
    );

    // Keep prefixes tight so customization keys like udfps_anim* / udfps_icon* /
    // lock_screen_custom_clock_face / lockscreen_use_double_line_clock are preserved.
    private static final String[] DENYLIST_PREFIXES = {
            "lockscreen.disabled",
            "lockscreen.password",
            "lockscreen.pin",
            "lockscreen.pattern",
            "lockscreen.biometric",
            "bluetooth_",
            "wifi_",
            "mobile_data",
            "data_roaming",
            "cdma_",
            "preferred_network_mode",
            "volte_",
            "vt_ims_",
            "wfc_",
            "carrier_",
            "sim_",
            "multi_sim_",
            "telephony_",
            "emergency_",
            "contacts_",
            "credential_",
            "autofill_",
            "nfc_",
            "uwb_",
            "adb_",
            "verifier_",
            "phenotype_",
            "gms_",
            "google_",
            "setup_",
            "provisioned",
            "user_setup_",
            "dropbox_",
            "sys_",
            "netstats_",
            "netpolicy_",
            "tcp_default_",
            "tether_",
            "captive_portal_",
            "ntp_",
            "cert_pin_",
            "updatable_driver_",
            "art_",
            "cached_apps_",
            "bouncer_",
            "biometric_",
            "fingerprint_enroll",
            "face_enroll",
            "face_template",
            "sfps_",
            "udfps_sensor_",
            "android.appbackup.",
            "statsd_",
            "bugreport_",
            "hdmi_",
            "cec_"
    };

    private SystemRomSettingsBackup() {}

    static void backup(Context context, Installer installer, int userId, File staging,
            SystemDataArchive.Writer writer, SystemDataArchive.Check check)
            throws IOException, JSONException {
        check.run();
        writer.row(new JSONObject()
                .put("kind", "meta")
                .put("schemaVersion", SCHEMA_VERSION)
                .put("hasWallpaperProps", true)
                .put("romVersion", SystemProperties.get("ro.alai.version",
                        SystemProperties.get("ro.alai.display.version", Build.DISPLAY)))
                .put("device", Build.DEVICE)
                .put("fingerprint", Build.FINGERPRINT)
                .put("sdkInt", Build.VERSION.SDK_INT)
                .put("timestampMs", System.currentTimeMillis()));

        final ContentResolver resolver = context.getContentResolver();
        backupTable(resolver, Settings.System.CONTENT_URI, TABLE_SYSTEM, writer, check);
        backupTable(resolver, Settings.Secure.CONTENT_URI, TABLE_SECURE, writer, check);
        backupTable(resolver, Settings.Global.CONTENT_URI, TABLE_GLOBAL, writer, check);

        backupWallpaperProps(writer, check);
        backupCustomImages(resolver, userId, writer, check);

        backupOverlays(userId, writer, check);
        backupWallpaper(context, WallpaperManager.FLAG_SYSTEM, "home", writer, check);
        backupWallpaper(context, WallpaperManager.FLAG_LOCK, "lock", writer, check);

        backupSettingsLocalFiles(userId, writer, check);
        backupPackageAllowlistedFiles(installer, PKG_LOCKSTYLES, userId, staging,
                LOCKSTYLES_ALLOWED_EXACT, LOCKSTYLES_ALLOWED_PREFIXES, writer, check);
        backupPackageAllowlistedFiles(installer, PKG_SYSTEMUI, userId, staging,
                SYSTEMUI_ALLOWED_EXACT, List.of(), writer, check);
        backupSdcardLunarisDir(userId, writer, check);
    }

    static void validate(JSONObject row, SystemDataArchive archive, SystemDataArchive.Check check)
            throws IOException, JSONException {
        final String kind = row.getString("kind");
        switch (kind) {
            case "meta": {
                final int schema = row.getInt("schemaVersion");
                require(schema >= 1 && schema <= SCHEMA_VERSION,
                        "Unsupported ROM settings backup schema");
                return;
            }
            case "setting": {
                final String table = row.getString("table");
                require(TABLE_SYSTEM.equals(table) || TABLE_SECURE.equals(table)
                        || TABLE_GLOBAL.equals(table), "Invalid settings table");
                final String key = row.getString("key");
                require(!key.isEmpty() && key.length() <= MAX_KEY_LENGTH, "Invalid setting key");
                if (!row.isNull("value")) {
                    final String value = row.getString("value");
                    require(value.length() <= MAX_VALUE_LENGTH, "Setting value too large");
                }
                return;
            }
            case "overlay": {
                final String pkg = row.getString("packageName");
                require(!pkg.isEmpty() && pkg.length() <= 255, "Invalid overlay package");
                return;
            }
            case "wallpaper_prop": {
                final String key = row.getString("key");
                require(WALLPAPER_PROPS.contains(key), "Unsupported wallpaper property");
                final String value = row.getString("value");
                require(value.length() <= 64, "Wallpaper property value too large");
                return;
            }
            case "custom_image": {
                final String table = row.getString("table");
                require(TABLE_SYSTEM.equals(table) || TABLE_SECURE.equals(table),
                        "Invalid custom image table");
                final String key = row.getString("key");
                require(!key.isEmpty() && key.length() <= MAX_KEY_LENGTH && !isDenied(key),
                        "Invalid custom image key");
                final String ext = row.getString("ext");
                require(IMAGE_EXTENSIONS.contains(ext), "Unsupported custom image extension");
                archive.validateBlob(row, check);
                return;
            }
            case "wallpaper": {
                final String target = row.getString("target");
                require("home".equals(target) || "lock".equals(target), "Invalid wallpaper target");
                archive.validateBlob(row, check);
                return;
            }
            case "file": {
                final String scope = row.getString("scope");
                final String path = row.getString("path");
                require(isSafeRelativePath(path), "Invalid backup file path");
                if (SCOPE_SETTINGS_CE.equals(scope)) {
                    require(isAllowed(path, SETTINGS_ALLOWED_EXACT, SETTINGS_ALLOWED_PREFIXES),
                            "Disallowed settings file path");
                } else if (SCOPE_APP_CE.equals(scope)) {
                    final String pkg = row.getString("pkg");
                    if (PKG_LOCKSTYLES.equals(pkg)) {
                        require(isAllowed(path, LOCKSTYLES_ALLOWED_EXACT, LOCKSTYLES_ALLOWED_PREFIXES),
                                "Disallowed LockStyles file path");
                    } else if (PKG_SYSTEMUI.equals(pkg)) {
                        require(isAllowed(path, SYSTEMUI_ALLOWED_EXACT, List.of()),
                                "Disallowed SystemUI file path");
                    } else {
                        throw new IOException("Unsupported backup package scope: " + pkg);
                    }
                } else if (SCOPE_SDCARD_LUNARIS.equals(scope)) {
                    require(path.length() <= 512, "Lunaris-OS file path too long");
                } else {
                    throw new IOException("Unsupported file backup scope: " + scope);
                }
                archive.validateBlob(row, check);
                return;
            }
            default:
                throw new IOException("Unknown ROM settings record kind: " + kind);
        }
    }

    static RestoreSummary restore(Context context, Installer installer, int userId, File staging,
            SystemDataArchive archive, SystemDataArchive.Check check) throws IOException {
        final RestoreSummary summary = new RestoreSummary();
        final ContentResolver resolver = context.getContentResolver();
        final Map<String, Map<String, String>> pendingAppFiles = new HashMap<>();
        final Map<String, Set<String>> presentKeys = new HashMap<>();
        final Map<String, String> wallpaperProps = new LinkedHashMap<>();
        final boolean[] hasWallpaperProps = {false};
        final List<JSONObject> customImages = new ArrayList<>();
        final List<JSONObject> overlays = new ArrayList<>();
        final List<JSONObject> wallpapers = new ArrayList<>();
        final List<JSONObject> settingsFiles = new ArrayList<>();
        final List<JSONObject> sdcardFiles = new ArrayList<>();

        archive.visit(row -> {
            check.run();
            final String kind = row.getString("kind");
            switch (kind) {
                case "meta":
                    if (row.optBoolean("hasWallpaperProps", false)) {
                        hasWallpaperProps[0] = true;
                    }
                    break;
                case "setting":
                    final String table = row.getString("table");
                    final String key = row.getString("key");
                    presentKeys.computeIfAbsent(table, k -> new HashSet<>()).add(key);
                    restoreSetting(resolver, userId, row, summary);
                    break;
                case "wallpaper_prop":
                    hasWallpaperProps[0] = true;
                    wallpaperProps.put(row.getString("key"), row.getString("value"));
                    break;
                case "custom_image":
                    customImages.add(row);
                    break;
                case "overlay":
                    overlays.add(row);
                    break;
                case "wallpaper":
                    wallpapers.add(row);
                    break;
                case "file": {
                    final String scope = row.getString("scope");
                    if (SCOPE_SETTINGS_CE.equals(scope)) {
                        settingsFiles.add(row);
                    } else if (SCOPE_APP_CE.equals(scope)) {
                        pendingAppFiles
                                .computeIfAbsent(row.getString("pkg"), k -> new LinkedHashMap<>())
                                .put(row.getString("path"), row.getString("file"));
                    } else if (SCOPE_SDCARD_LUNARIS.equals(scope)) {
                        sdcardFiles.add(row);
                    }
                    break;
                }
                default:
                    break;
            }
        }, check);

        clearAbsentCustomizationSettings(resolver, userId, presentKeys, summary, check);
        if (hasWallpaperProps[0]) {
            restoreWallpaperProps(wallpaperProps, summary, check);
        }
        restoreOverlays(userId, overlays, summary, check);
        restoreWallpapers(context, wallpapers, archive, summary, check);
        restoreSettingsLocalFiles(context, userId, settingsFiles, archive, summary, check);

        restorePackageAllowlistedFiles(context, installer, PKG_LOCKSTYLES, userId, staging,
                pendingAppFiles.getOrDefault(PKG_LOCKSTYLES, Map.of()),
                LOCKSTYLES_ALLOWED_EXACT, archive, summary, check);
        restorePackageAllowlistedFiles(context, installer, PKG_SYSTEMUI, userId, staging,
                pendingAppFiles.getOrDefault(PKG_SYSTEMUI, Map.of()),
                SYSTEMUI_ALLOWED_EXACT, archive, summary, check);

        restoreSdcardLunarisDir(userId, sdcardFiles, archive, summary, check);
        restoreCustomImages(resolver, userId, customImages, archive, summary, check);
        restartSystemUi(userId);
        return summary;
    }

    static final class RestoreSummary {
        int restored;
        int failed;
        String firstError;

        void ok() { restored++; }
        void fail(String msg) {
            failed++;
            if (firstError == null && msg != null && !msg.isEmpty()) firstError = msg;
        }
    }

    private static boolean isDenied(String key) {
        if (key == null || key.isEmpty()) return true;
        if (ALLOWLIST_EXACT.contains(key)) return false;
        if (DENYLIST_EXACT.contains(key)) return true;
        for (String prefix : DENYLIST_PREFIXES) {
            if (key.startsWith(prefix)) return true;
        }
        return false;
    }

    private static boolean isResettableCustomizationKey(String key) {
        if (CUSTOMIZATION_KEY_EXACT.contains(key)) return true;
        for (String prefix : CUSTOMIZATION_KEY_PREFIXES) {
            if (key.startsWith(prefix)) return true;
        }
        return false;
    }

    private static boolean isCustomizationOverlay(OverlayInfo info) {
        if (info.category != null && info.category.startsWith("android.theme.customization.")) {
            return true;
        }
        final String pkg = info.packageName;
        if (pkg == null) return false;
        for (String prefix : CUSTOMIZATION_OVERLAY_PREFIXES) {
            if (pkg.startsWith(prefix)) return true;
        }
        return false;
    }

    private static void clearAbsentCustomizationSettings(ContentResolver resolver, int userId,
            Map<String, Set<String>> presentKeys, RestoreSummary summary,
            SystemDataArchive.Check check) throws IOException {
        clearAbsentForTable(resolver, userId, Settings.System.CONTENT_URI, TABLE_SYSTEM,
                presentKeys.get(TABLE_SYSTEM), summary, check);
        clearAbsentForTable(resolver, userId, Settings.Secure.CONTENT_URI, TABLE_SECURE,
                presentKeys.get(TABLE_SECURE), summary, check);
        clearAbsentForTable(resolver, userId, Settings.Global.CONTENT_URI, TABLE_GLOBAL,
                presentKeys.get(TABLE_GLOBAL), summary, check);
    }

    private static void clearAbsentForTable(ContentResolver resolver, int userId, Uri uri,
            String table, Set<String> present, RestoreSummary summary,
            SystemDataArchive.Check check) throws IOException {
        if (present == null || present.isEmpty()) return;
        final List<String> toClear = new ArrayList<>();
        try (Cursor cursor = resolver.query(uri, new String[]{"name"}, null, null, null)) {
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                check.run();
                final String key = cursor.getString(0);
                if (key == null || present.contains(key) || isDenied(key)
                        || !isResettableCustomizationKey(key)) {
                    continue;
                }
                toClear.add(key);
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Failed to query " + table + " for stale key cleanup", e);
            return;
        }
        for (String key : toClear) {
            check.run();
            try {
                switch (table) {
                    case TABLE_SYSTEM:
                        Settings.System.putStringForUser(resolver, key, null, userId);
                        break;
                    case TABLE_SECURE:
                        Settings.Secure.putStringForUser(resolver, key, null, userId);
                        break;
                    case TABLE_GLOBAL:
                        Settings.Global.putString(resolver, key, null);
                        break;
                    default:
                        continue;
                }
                summary.ok();
            } catch (RuntimeException e) {
                Slog.w(TAG, "Could not reset absent setting " + table + ":" + key + ": "
                        + e.getMessage());
                summary.fail(table + ":" + key);
            }
        }
    }

    private static void backupTable(ContentResolver resolver, Uri uri, String table,
            SystemDataArchive.Writer writer, SystemDataArchive.Check check)
            throws IOException, JSONException {
        try (Cursor cursor = resolver.query(uri, new String[]{"name", "value"}, null, null, null)) {
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                check.run();
                final String key = cursor.getString(0);
                if (isDenied(key) || key.length() > MAX_KEY_LENGTH) continue;
                final String value = cursor.getString(1);
                if (value == null || value.length() > MAX_VALUE_LENGTH) continue;
                writer.row(new JSONObject()
                        .put("kind", "setting")
                        .put("table", table)
                        .put("key", key)
                        .put("value", value));
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Failed to read settings table " + table, e);
        }
    }

    private static void restoreSetting(ContentResolver resolver, int userId, JSONObject row,
            RestoreSummary summary) throws JSONException {
        final String table = row.getString("table");
        final String key = row.getString("key");
        if (isDenied(key) || row.isNull("value")) return;
        final String value = row.getString("value");
        try {
            final boolean applied;
            switch (table) {
                case TABLE_SYSTEM:
                    applied = Settings.System.putStringForUser(resolver, key, value, userId);
                    break;
                case TABLE_SECURE:
                    applied = Settings.Secure.putStringForUser(resolver, key, value, userId);
                    break;
                case TABLE_GLOBAL:
                    applied = Settings.Global.putString(resolver, key, value);
                    break;
                default:
                    applied = false;
            }
            if (applied) summary.ok();
            else summary.fail("Could not apply " + table + ":" + key);
        } catch (RuntimeException e) {
            Slog.w(TAG, "Skipping setting " + table + ":" + key + ": " + e.getMessage());
            summary.fail(table + ":" + key);
        }
    }

    private static void backupWallpaperProps(SystemDataArchive.Writer writer,
            SystemDataArchive.Check check) throws IOException, JSONException {
        for (String key : WALLPAPER_PROPS) {
            check.run();
            final String value = SystemProperties.get(key, "");
            if (value.isEmpty() || value.length() > 64) continue;
            writer.row(new JSONObject()
                    .put("kind", "wallpaper_prop")
                    .put("key", key)
                    .put("value", value));
        }
    }

    private static void restoreWallpaperProps(Map<String, String> props, RestoreSummary summary,
            SystemDataArchive.Check check) throws IOException {
        for (String key : WALLPAPER_PROPS) {
            check.run();
            final String value = props.getOrDefault(key, "");
            try {
                SystemProperties.set(key, value);
                summary.ok();
            } catch (RuntimeException e) {
                Slog.w(TAG, "Could not restore wallpaper property " + key + ": " + e.getMessage());
                summary.fail(key);
            }
        }
    }

    private static boolean isCandidateCustomImageKey(String key) {
        if (CUSTOM_IMAGE_KEYS.contains(key)) return true;
        return isResettableCustomizationKey(key)
                && (key.contains("image") || key.contains("logo")
                || key.contains("header") || key.contains("wallpaper"));
    }

    private static void backupCustomImages(ContentResolver resolver, int userId,
            SystemDataArchive.Writer writer, SystemDataArchive.Check check)
            throws IOException, JSONException {
        backupCustomImagesForTable(resolver, userId, Settings.System.CONTENT_URI, TABLE_SYSTEM,
                writer, check);
        backupCustomImagesForTable(resolver, userId, Settings.Secure.CONTENT_URI, TABLE_SECURE,
                writer, check);
    }

    private static void backupCustomImagesForTable(ContentResolver resolver, int userId, Uri uri,
            String table, SystemDataArchive.Writer writer, SystemDataArchive.Check check)
            throws IOException, JSONException {
        final String lunarisRoot = "/data/media/" + userId + "/Lunaris-OS/";
        final String settingsClockPrefix = "/data/user/" + userId + "/" + PKG_LOCKSTYLES + "/files/clock_images/";
        final String settingsVideoPrefix = "/data/user/" + userId + "/" + PKG_SETTINGS + "/files/video_wallpapers/";
        try (Cursor cursor = resolver.query(uri, new String[]{"name", "value"}, null, null, null)) {
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                check.run();
                final String key = cursor.getString(0);
                final String value = cursor.getString(1);
                if (key == null || value == null || value.isEmpty() || isDenied(key)
                        || !isCandidateCustomImageKey(key)) {
                    continue;
                }
                if (value.startsWith("content://")) {
                    if (value.startsWith("content://org.lunaris.lockstyles.models/")) continue;
                    backupCustomImageUri(resolver, table, key, Uri.parse(value), writer, check);
                    continue;
                }
                final String rawPath = value.startsWith("file://")
                        ? Uri.parse(value).getPath() : value;
                if (rawPath == null || !rawPath.startsWith("/")) continue;
                final String mapped = mapToMediaPath(rawPath, userId);
                final File file = new File(mapped);
                if (!file.isFile() || Files.isSymbolicLink(file.toPath())) continue;
                final String canonical = file.getCanonicalPath();
                // Skip assets already captured by dedicated scopes.
                if (canonical.startsWith(lunarisRoot)
                        || canonical.startsWith(settingsClockPrefix)
                        || canonical.startsWith(settingsVideoPrefix)) {
                    continue;
                }
                final String ext = extractImageExt(canonical);
                if (ext == null) continue;
                final long len = file.length();
                if (len <= 0 || len > MAX_FILE_BYTES) continue;
                try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
                    final JSONObject row = writer.blob(in)
                            .put("kind", "custom_image")
                            .put("table", table)
                            .put("key", key)
                            .put("ext", ext);
                    writer.row(row);
                } catch (IOException e) {
                    Slog.w(TAG, "Skipping custom image " + key + ": " + e.getMessage());
                }
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Failed scanning custom images in " + table, e);
        }
    }

    private static void backupCustomImageUri(ContentResolver resolver, String table, String key,
            Uri uri, SystemDataArchive.Writer writer, SystemDataArchive.Check check)
            throws IOException, JSONException {
        final String mime;
        try {
            mime = resolver.getType(uri);
        } catch (RuntimeException e) {
            Slog.w(TAG, "Skipping unreadable custom image URI for " + key + ": " + e.getMessage());
            return;
        }
        if (mime == null || !mime.startsWith("image/")) return;
        final String ext = extFromMime(mime);
        if (ext == null) return;
        check.run();
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) return;
            final JSONObject row = writer.blob(in)
                    .put("kind", "custom_image")
                    .put("table", table)
                    .put("key", key)
                    .put("ext", ext);
            writer.row(row);
        } catch (IOException | RuntimeException e) {
            Slog.w(TAG, "Skipping custom image URI " + key + ": " + e.getMessage());
        }
    }

    private static void restoreCustomImages(ContentResolver resolver, int userId,
            List<JSONObject> customImages, SystemDataArchive archive, RestoreSummary summary,
            SystemDataArchive.Check check) throws IOException {
        if (customImages.isEmpty()) return;
        final File outDir = new File("/data/media/" + userId + "/" + RESTORED_ASSETS_DIR);
        if (!outDir.isDirectory() && !outDir.mkdirs()) {
            Slog.w(TAG, "Cannot create " + outDir.getAbsolutePath());
            summary.fail("custom_image_dir");
            return;
        }
        for (JSONObject row : customImages) {
            check.run();
            try {
                final String table = row.getString("table");
                final String key = row.getString("key");
                final String ext = row.getString("ext");
                final String blob = row.getString("file");
                if (isDenied(key) || !IMAGE_EXTENSIONS.contains(ext)) continue;
                final String safeKey = key.replaceAll("[^A-Za-z0-9._-]", "_");
                final String prefix = safeKey + "_";
                final File[] old = outDir.listFiles(
                        (d, n) -> n.startsWith(prefix) && n.indexOf('_', prefix.length()) < 0);
                if (old != null) {
                    for (File f : old) f.delete();
                }
                final String hashPrefix = row.optString("sha256", "asset");
                final String shortHash = hashPrefix.length() >= 8
                        ? hashPrefix.substring(0, 8) : hashPrefix;
                final String fileName = safeKey + "_" + shortHash + "." + ext;
                final File dest = new File(outDir, fileName);
                try (InputStream in = archive.openBlob(blob);
                     OutputStream out = new BufferedOutputStream(new FileOutputStream(dest))) {
                    copyStream(in, out, check);
                }
                final String publicPath = "/sdcard/" + RESTORED_ASSETS_DIR + "/" + fileName;
                final boolean applied;
                if (TABLE_SYSTEM.equals(table)) {
                    applied = Settings.System.putStringForUser(resolver, key, publicPath, userId);
                } else if (TABLE_SECURE.equals(table)) {
                    applied = Settings.Secure.putStringForUser(resolver, key, publicPath, userId);
                } else {
                    applied = false;
                }
                if (applied) summary.ok();
                else summary.fail("custom_image:" + key);
            } catch (IOException | JSONException | RuntimeException e) {
                Slog.w(TAG, "Custom image restore failed: " + e.getMessage());
                summary.fail(row.optString("key", "custom_image"));
            }
        }
    }

    private static String mapToMediaPath(String rawPath, int userId) {
        if (rawPath.startsWith("/sdcard/")) {
            return "/data/media/" + userId + "/" + rawPath.substring("/sdcard/".length());
        }
        final String emulatedPrefix = "/storage/emulated/" + userId + "/";
        if (rawPath.startsWith(emulatedPrefix)) {
            return "/data/media/" + userId + "/" + rawPath.substring(emulatedPrefix.length());
        }
        return rawPath;
    }

    private static String extractImageExt(String path) {
        final int dot = path.lastIndexOf('.');
        if (dot < 0 || dot == path.length() - 1) return null;
        final String ext = path.substring(dot + 1).toLowerCase();
        return IMAGE_EXTENSIONS.contains(ext) ? ext : null;
    }

    private static String extFromMime(String mime) {
        switch (mime.toLowerCase()) {
            case "image/png": return "png";
            case "image/jpeg":
            case "image/jpg": return "jpg";
            case "image/webp": return "webp";
            case "image/gif": return "gif";
            case "image/bmp":
            case "image/x-ms-bmp": return "bmp";
            default: return null;
        }
    }

    private static void backupOverlays(int userId, SystemDataArchive.Writer writer,
            SystemDataArchive.Check check) throws IOException, JSONException {
        final IOverlayManager om = IOverlayManager.Stub.asInterface(
                ServiceManager.getService(Context.OVERLAY_SERVICE));
        if (om == null) return;
        try {
            final Map<String, List<OverlayInfo>> all = om.getAllOverlays(userId);
            if (all == null) return;
            for (List<OverlayInfo> infos : all.values()) {
                if (infos == null) continue;
                for (OverlayInfo info : infos) {
                    check.run();
                    if (info == null || !info.isEnabled() || !info.isMutable) continue;
                    writer.row(new JSONObject()
                            .put("kind", "overlay")
                            .put("packageName", info.packageName)
                            .put("targetPackageName", info.targetPackageName)
                            .put("category", info.category != null ? info.category : ""));
                }
            }
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Failed to query overlays for user " + userId, e);
        }
    }

    private static void restoreOverlays(int userId, List<JSONObject> overlays,
            RestoreSummary summary, SystemDataArchive.Check check) throws IOException {
        final IOverlayManager om = IOverlayManager.Stub.asInterface(
                ServiceManager.getService(Context.OVERLAY_SERVICE));
        if (om == null) return;
        final Set<String> wanted = new HashSet<>();
        for (JSONObject row : overlays) {
            final String pkg = row.optString("packageName", "");
            if (!pkg.isEmpty()) wanted.add(pkg);
        }
        try {
            final Map<String, List<OverlayInfo>> all = om.getAllOverlays(userId);
            if (all != null) {
                for (List<OverlayInfo> infos : all.values()) {
                    if (infos == null) continue;
                    for (OverlayInfo info : infos) {
                        check.run();
                        if (info == null || !info.isMutable || !info.isEnabled()
                                || wanted.contains(info.packageName)
                                || !isCustomizationOverlay(info)) {
                            continue;
                        }
                        if (om.setEnabled(info.packageName, false, userId)) {
                            summary.ok();
                        } else {
                            summary.fail("Disable overlay " + info.packageName);
                        }
                    }
                }
            }
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Failed to disable stale overlays for user " + userId, e);
        }
        for (String pkg : wanted) {
            check.run();
            try {
                final OverlayInfo info = om.getOverlayInfo(pkg, userId);
                if (info == null || !info.isMutable) continue;
                if (info.isEnabled() || om.setEnabled(pkg, true, userId)) {
                    summary.ok();
                } else {
                    summary.fail("Overlay " + pkg);
                }
            } catch (RemoteException | RuntimeException e) {
                Slog.w(TAG, "Skipping overlay " + pkg + ": " + e.getMessage());
            }
        }
    }

    private static void backupWallpaper(Context context, int which, String target,
            SystemDataArchive.Writer writer, SystemDataArchive.Check check)
            throws IOException, JSONException {
        check.run();
        final WallpaperManager wm = context.getSystemService(WallpaperManager.class);
        if (wm == null) return;
        try (ParcelFileDescriptor pfd = wm.getWallpaperFile(which)) {
            if (pfd == null) return;
            final long size = pfd.getStatSize();
            if (size == 0 || size > MAX_FILE_BYTES) return;
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
                final JSONObject blob = writer.blob(in);
                writer.row(blob.put("kind", "wallpaper").put("target", target));
            }
        } catch (IOException | RuntimeException e) {
            Slog.w(TAG, "Skipping wallpaper backup (" + target + "): " + e.getMessage());
        }
    }

    private static void restoreWallpapers(Context context, List<JSONObject> wallpapers,
            SystemDataArchive archive, RestoreSummary summary, SystemDataArchive.Check check)
            throws IOException {
        if (wallpapers.isEmpty()) return;
        final WallpaperManager wm = context.getSystemService(WallpaperManager.class);
        if (wm == null) return;
        boolean hasHome = false;
        boolean hasLock = false;
        for (JSONObject row : wallpapers) {
            check.run();
            final String target = row.optString("target", "");
            final boolean isLock = "lock".equals(target);
            if (isLock) hasLock = true;
            else hasHome = true;
            final int which = isLock
                    ? WallpaperManager.FLAG_LOCK : WallpaperManager.FLAG_SYSTEM;
            try (InputStream in = archive.openBlob(row.getString("file"))) {
                wm.setStream(in, null, true, which);
                summary.ok();
            } catch (IOException | JSONException | RuntimeException e) {
                Slog.w(TAG, "Wallpaper restore failed (" + target + "): " + e.getMessage());
                summary.fail("wallpaper:" + target);
            }
        }
        // Clear any separate lockscreen wallpaper if the backup used a shared home/lock wallpaper.
        if (hasHome && !hasLock) {
            try {
                wm.clear(WallpaperManager.FLAG_LOCK);
                summary.ok();
            } catch (IOException | RuntimeException e) {
                Slog.w(TAG, "Could not clear stale lockscreen wallpaper: " + e.getMessage());
            }
        }
    }

    private static void backupSettingsLocalFiles(int userId, SystemDataArchive.Writer writer,
            SystemDataArchive.Check check) throws IOException, JSONException {
        final File root = new File("/data/user/" + userId + "/" + PKG_SETTINGS);
        if (!root.isDirectory()) return;
        for (String rel : SETTINGS_ALLOWED_EXACT) {
            backupSingleFile(root, rel, SCOPE_SETTINGS_CE, null, writer, check);
        }
        for (String prefix : SETTINGS_ALLOWED_PREFIXES) {
            backupDirectoryTree(root, new File(root, prefix), SCOPE_SETTINGS_CE, null,
                    writer, check);
        }
    }

    private static void restoreSettingsLocalFiles(Context context, int userId,
            List<JSONObject> files, SystemDataArchive archive, RestoreSummary summary,
            SystemDataArchive.Check check) throws IOException {
        final File root = new File("/data/user/" + userId + "/" + PKG_SETTINGS);
        final Set<String> restoredPaths = new HashSet<>();
        int uid = -1;
        try {
            uid = context.getPackageManager().getApplicationInfoAsUser(PKG_SETTINGS, 0, userId).uid;
        } catch (PackageManager.NameNotFoundException ignored) {}
        for (JSONObject row : files) {
            check.run();
            try {
                final String rel = row.getString("path");
                if (!isSafeRelativePath(rel)
                        || !isAllowed(rel, SETTINGS_ALLOWED_EXACT, SETTINGS_ALLOWED_PREFIXES)) {
                    continue;
                }
                restoredPaths.add(rel);
                final File dest = new File(root, rel);
                final File parent = dest.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                    if (uid > 0) {
                        try { Os.chown(parent.getAbsolutePath(), uid, uid); } catch (ErrnoException ignored) {}
                        try { Os.chmod(parent.getAbsolutePath(), 0770); } catch (ErrnoException ignored) {}
                    }
                    SELinux.restorecon(parent);
                }
                try (InputStream in = archive.openBlob(row.getString("file"));
                     OutputStream out = new BufferedOutputStream(new FileOutputStream(dest))) {
                    copyStream(in, out, check);
                }
                if (uid > 0) {
                    try { Os.chown(dest.getAbsolutePath(), uid, uid); } catch (ErrnoException ignored) {}
                    try { Os.chmod(dest.getAbsolutePath(), 0660); } catch (ErrnoException ignored) {}
                }
                SELinux.restorecon(dest);
                summary.ok();
            } catch (IOException | JSONException | RuntimeException e) {
                Slog.w(TAG, "Settings local file restore failed: " + e.getMessage());
                summary.fail(row.optString("path", "settings-file"));
            }
        }
        for (String rel : SETTINGS_ALLOWED_EXACT) {
            if (restoredPaths.contains(rel)) continue;
            final File stale = new File(root, rel);
            if (stale.isFile() && stale.delete()) {
                summary.ok();
            }
        }
    }

    private static void backupSdcardLunarisDir(int userId, SystemDataArchive.Writer writer,
            SystemDataArchive.Check check) throws IOException, JSONException {
        final File root = new File("/data/media/" + userId + "/Lunaris-OS");
        if (!root.isDirectory()) return;
        backupDirectoryTree(root, root, SCOPE_SDCARD_LUNARIS, null, writer, check);
    }

    private static void restoreSdcardLunarisDir(int userId, List<JSONObject> files,
            SystemDataArchive archive, RestoreSummary summary, SystemDataArchive.Check check)
            throws IOException {
        if (files.isEmpty()) return;
        final File root = new File("/data/media/" + userId + "/Lunaris-OS");
        for (JSONObject row : files) {
            check.run();
            try {
                final String rel = row.getString("path");
                if (!isSafeRelativePath(rel)) continue;
                final File dest = new File(root, rel);
                final File parent = dest.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IOException("Cannot create " + parent.getAbsolutePath());
                }
                try (InputStream in = archive.openBlob(row.getString("file"));
                     OutputStream out = new BufferedOutputStream(new FileOutputStream(dest))) {
                    copyStream(in, out, check);
                }
                summary.ok();
            } catch (IOException | JSONException | RuntimeException e) {
                Slog.w(TAG, "Lunaris-OS asset restore skipped: " + e.getMessage());
                summary.fail("Lunaris-OS/" + row.optString("path", ""));
            }
        }
    }

    private static void backupSingleFile(File root, String rel, String scope, String pkg,
            SystemDataArchive.Writer writer, SystemDataArchive.Check check)
            throws IOException, JSONException {
        final File file = new File(root, rel);
        if (!file.isFile() || Files.isSymbolicLink(file.toPath())) return;
        final long len = file.length();
        if (len <= 0 || len > MAX_FILE_BYTES) return;
        check.run();
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            final JSONObject row = writer.blob(in)
                    .put("kind", "file")
                    .put("scope", scope)
                    .put("path", rel);
            if (pkg != null) row.put("pkg", pkg);
            writer.row(row);
        } catch (IOException e) {
            Slog.w(TAG, "Skipping unreadable file " + file + ": " + e.getMessage());
        }
    }

    private static void backupDirectoryTree(File root, File dir, String scope, String pkg,
            SystemDataArchive.Writer writer, SystemDataArchive.Check check)
            throws IOException, JSONException {
        if (!dir.isDirectory() || Files.isSymbolicLink(dir.toPath())) return;
        final File[] children = dir.listFiles();
        if (children == null) return;
        final String rootPath = root.getCanonicalPath() + File.separator;
        for (File child : children) {
            check.run();
            if (Files.isSymbolicLink(child.toPath())) continue;
            if (child.isDirectory()) {
                backupDirectoryTree(root, child, scope, pkg, writer, check);
            } else if (child.isFile()) {
                final String canonical = child.getCanonicalPath();
                if (!canonical.startsWith(rootPath)) continue;
                final String rel = canonical.substring(rootPath.length()).replace('\\', '/');
                if (!isSafeRelativePath(rel)) continue;
                backupSingleFile(root, rel, scope, pkg, writer, check);
            }
        }
    }

    private static void backupPackageAllowlistedFiles(Installer installer, String pkg,
            int userId, File staging, Set<String> exact, List<String> prefixes,
            SystemDataArchive.Writer writer, SystemDataArchive.Check check)
            throws IOException, JSONException {
        check.run();
        final File tar = File.createTempFile("rom-ce-", ".tar", staging);
        try {
            try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(tar,
                    ParcelFileDescriptor.MODE_CREATE
                            | ParcelFileDescriptor.MODE_WRITE_ONLY
                            | ParcelFileDescriptor.MODE_TRUNCATE)) {
                installer.tarAppData(pkg, userId, Installer.FLAG_STORAGE_CE, pfd, true);
            } catch (InstallerException | IOException e) {
                Slog.w(TAG, "Skipping package tar for " + pkg + ": " + e.getMessage());
                return;
            }
            if (tar.length() <= 1024L) return;
            try (TarArchiveInputStream in = new TarArchiveInputStream(
                    new BufferedInputStream(new FileInputStream(tar)))) {
                TarArchiveEntry entry;
                while ((entry = in.getNextTarEntry()) != null) {
                    check.run();
                    if (entry.isDirectory() || entry.isSymbolicLink() || entry.isLink()) continue;
                    final String rel = normalizeTarPath(entry.getName());
                    if (!isSafeRelativePath(rel) || !isAllowed(rel, exact, prefixes)) continue;
                    final long size = entry.getSize();
                    if (size <= 0 || size > MAX_FILE_BYTES) continue;
                    final JSONObject row = writer.blob(in)
                            .put("kind", "file")
                            .put("scope", SCOPE_APP_CE)
                            .put("pkg", pkg)
                            .put("path", rel);
                    writer.row(row);
                }
            }
        } finally {
            tar.delete();
        }
    }

    private static void restorePackageAllowlistedFiles(Context context, Installer installer,
            String pkg, int userId, File staging, Map<String, String> relToBlob,
            Set<String> exactAllowed, SystemDataArchive archive, RestoreSummary summary,
            SystemDataArchive.Check check) throws IOException {
        final Set<String> staleExact = new HashSet<>();
        for (String rel : exactAllowed) {
            if (!relToBlob.containsKey(rel)) staleExact.add(rel);
        }
        if (relToBlob.isEmpty() && staleExact.isEmpty()) return;
        final ApplicationInfo ai;
        try {
            ai = context.getPackageManager().getApplicationInfoAsUser(pkg, 0, userId);
        } catch (PackageManager.NameNotFoundException e) {
            Slog.w(TAG, "Package not installed, skipping prefs restore: " + pkg);
            return;
        }
        final int appId = UserHandle.getAppId(ai.uid);
        final String seInfo = ai.seInfo != null ? ai.seInfo : "default";

        // Stop non-persistent packages before merging CE data.
        if (!PKG_SYSTEMUI.equals(pkg)) {
            final ActivityManager am = context.getSystemService(ActivityManager.class);
            if (am != null) {
                try { am.forceStopPackageAsUser(pkg, userId); } catch (RuntimeException ignored) {}
            }
        }

        final File currentTar = File.createTempFile("rom-cur-", ".tar", staging);
        final File mergedTar = File.createTempFile("rom-mrg-", ".tar", staging);
        final Set<String> written = new HashSet<>();
        int removedStale = 0;
        try {
            boolean hasCurrent = false;
            try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(currentTar,
                    ParcelFileDescriptor.MODE_CREATE
                            | ParcelFileDescriptor.MODE_WRITE_ONLY
                            | ParcelFileDescriptor.MODE_TRUNCATE)) {
                installer.tarAppData(pkg, userId, Installer.FLAG_STORAGE_CE, pfd, true);
                hasCurrent = currentTar.length() > 1024L;
            } catch (InstallerException | IOException e) {
                Slog.w(TAG, "Could not snapshot current CE data for " + pkg + ": " + e.getMessage());
                summary.fail(pkg);
                return;
            }

            if (relToBlob.isEmpty() && !hasCurrent) return;

            try (TarArchiveOutputStream out = new TarArchiveOutputStream(
                    new BufferedOutputStream(new FileOutputStream(mergedTar)))) {
                out.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
                out.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);

                // 1. Copy every existing entry except replaced or stale allowlisted prefs.
                if (hasCurrent) {
                    try (TarArchiveInputStream in = new TarArchiveInputStream(
                            new BufferedInputStream(new FileInputStream(currentTar)))) {
                        TarArchiveEntry entry;
                        while ((entry = in.getNextTarEntry()) != null) {
                            check.run();
                            final String rel = normalizeTarPath(entry.getName());
                            if (relToBlob.containsKey(rel)) continue;
                            if (staleExact.contains(rel)) {
                                removedStale++;
                                continue;
                            }
                            final TarArchiveEntry copy = new TarArchiveEntry(entry.getName());
                            copy.setMode(entry.getMode());
                            copy.setModTime(entry.getModTime());
                            if (entry.isDirectory()) {
                                out.putArchiveEntry(copy);
                                out.closeArchiveEntry();
                            } else if (entry.isSymbolicLink()) {
                                final TarArchiveEntry sym = new TarArchiveEntry(
                                        entry.getName(), TarArchiveEntry.LF_SYMLINK);
                                sym.setLinkName(entry.getLinkName());
                                sym.setMode(entry.getMode());
                                out.putArchiveEntry(sym);
                                out.closeArchiveEntry();
                            } else if (!entry.isLink()) {
                                copy.setSize(entry.getSize());
                                out.putArchiveEntry(copy);
                                copyStream(in, out, check);
                                out.closeArchiveEntry();
                            }
                            written.add(rel);
                        }
                    }
                }

                if (relToBlob.isEmpty() && removedStale == 0) return;

                // 2. Ensure parent directories exist and append backed-up allowlisted files.
                for (Map.Entry<String, String> f : relToBlob.entrySet()) {
                    check.run();
                    final String rel = f.getKey();
                    ensureTarParents(out, rel, written);
                    final File tmp = File.createTempFile("rom-blob-", ".bin", staging);
                    try {
                        try (InputStream bin = archive.openBlob(f.getValue());
                             OutputStream bout = new BufferedOutputStream(new FileOutputStream(tmp))) {
                            copyStream(bin, bout, check);
                        }
                        final TarArchiveEntry ne = new TarArchiveEntry(rel);
                        ne.setMode(0100660);
                        ne.setSize(tmp.length());
                        out.putArchiveEntry(ne);
                        try (InputStream tin = new BufferedInputStream(new FileInputStream(tmp))) {
                            copyStream(tin, out, check);
                        }
                        out.closeArchiveEntry();
                        summary.ok();
                    } finally {
                        tmp.delete();
                    }
                }
                out.finish();
            }

            for (int i = 0; i < removedStale; i++) summary.ok();

            try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(mergedTar,
                    ParcelFileDescriptor.MODE_READ_ONLY)) {
                installer.untarAppData(pkg, userId, Installer.FLAG_STORAGE_CE,
                        appId, seInfo, pfd);
            }
        } catch (InstallerException | IOException | RuntimeException e) {
            Slog.w(TAG, "Failed restoring allowlisted files for " + pkg + ": " + e.getMessage());
            summary.fail(pkg);
        } finally {
            currentTar.delete();
            mergedTar.delete();
        }
    }

    private static void ensureTarParents(TarArchiveOutputStream out, String rel,
            Set<String> written) throws IOException {
        int idx = rel.indexOf('/');
        while (idx > 0) {
            final String dir = rel.substring(0, idx);
            if (written.add(dir)) {
                final TarArchiveEntry d = new TarArchiveEntry(dir + "/");
                d.setMode(040770);
                out.putArchiveEntry(d);
                out.closeArchiveEntry();
            }
            idx = rel.indexOf('/', idx + 1);
        }
    }

    private static void restartSystemUi(int userId) {
        try {
            final List<ActivityManager.RunningAppProcessInfo> procs =
                    ActivityManager.getService().getRunningAppProcesses();
            if (procs == null) return;
            for (ActivityManager.RunningAppProcessInfo proc : procs) {
                if (PKG_SYSTEMUI.equals(proc.processName)
                        && UserHandle.getUserId(proc.uid) == userId) {
                    Slog.i(TAG, "Restarting SystemUI (pid=" + proc.pid + ") after ROM settings restore");
                    Process.killProcess(proc.pid);
                    return;
                }
            }
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Could not restart SystemUI after restore: " + e.getMessage());
        }
    }

    private static String normalizeTarPath(String raw) {
        if (raw == null) return "";
        String s = raw;
        while (s.startsWith("./")) s = s.substring(2);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static boolean isSafeRelativePath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("/") || path.contains("\0")
                || path.contains("\\")) {
            return false;
        }
        for (String part : path.split("/")) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return false;
        }
        return true;
    }

    private static boolean isAllowed(String rel, Set<String> exact, List<String> prefixes) {
        if (exact.contains(rel)) return true;
        for (String prefix : prefixes) {
            if (rel.startsWith(prefix)) return true;
        }
        return false;
    }

    private static void copyStream(InputStream in, OutputStream out, SystemDataArchive.Check check)
            throws IOException {
        final byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) {
            check.run();
            out.write(buf, 0, n);
        }
    }
}

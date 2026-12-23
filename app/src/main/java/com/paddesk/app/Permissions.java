package com.paddesk.app;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** Standard permission catalog mirroring spec/permissions.json. */
public final class Permissions {
    private Permissions() {}

    public static final Set<String> KNOWN = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "core.ui.window", "core.ui.fullscreen", "core.ui.overlay", "core.ui.multiwindow",
            "core.storage.module", "core.storage.shared.read", "core.storage.shared.write",
            "core.net.localhost", "core.net.lan", "core.net.internet", "core.net.listen",
            "core.net.discovery", "core.net.pair",
            "core.apps.query", "core.apps.launch", "core.apps.result",
            "core.display.capture", "core.display.present", "core.display.virtual", "core.display.snapshot",
            "core.display.brightness",
            "core.input.inject.pointer", "core.input.inject.key", "core.input.inject.gesture",
            "core.input.accessibility", "core.input.capture",
            "core.media.camera", "core.media.microphone", "core.media.playback",
            "core.media.record", "core.media.encode", "core.media.volume",
            "core.voice.wakeword",
            "core.system.boot", "core.system.foreground", "core.system.wakelock",
            "core.system.settings", "core.system.install", "core.system.launcher",
            "core.system.alarm", "core.system.browser",
            "core.sensors.device", "core.sensors.location", "core.sensors.bluetooth", "core.sensors.usb",
            "core.notify.post", "core.notify.sound",
            "core.clipboard.read", "core.clipboard.write",
            "core.events.publish", "core.events.subscribe",
            "core.module.link",
            "core.bridge.device", "core.bridge.stream", "core.bridge.session",
            "core.config.read", "core.config.write", "core.diag.read"
    )));

    /** Normal-risk permissions are granted by default per spec section 5.2. */
    public static final Set<String> NORMAL = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "core.ui.window", "core.ui.fullscreen", "core.storage.module", "core.net.localhost",
            "core.apps.query", "core.notify.sound", "core.events.publish", "core.events.subscribe",
            "core.module.link",
            "core.config.read", "core.config.write"
    )));

    public static boolean isKnown(String permission) {
        return permission != null && KNOWN.contains(permission);
    }

    public static boolean isNormal(String permission) {
        return permission != null && NORMAL.contains(permission);
    }
}

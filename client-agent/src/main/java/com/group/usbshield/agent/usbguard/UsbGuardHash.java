package com.group.usbshield.agent.usbguard;

import java.util.regex.Pattern;

/** The exact HASH identity accepted for server-managed policy. */
public final class UsbGuardHash {
    private static final Pattern HASH = Pattern.compile("[a-zA-Z0-9+/=_:.\\-]{1,255}");
    private static final Pattern ALPHANUMERIC = Pattern.compile("[a-zA-Z0-9]");
    private static final Pattern VID_PID = Pattern.compile("[a-fA-F0-9]{4}:[a-fA-F0-9]{4}");

    private UsbGuardHash() {}

    public static boolean valid(String value) {
        return value != null && HASH.matcher(value).matches() && ALPHANUMERIC.matcher(value).find()
                && !VID_PID.matcher(value).matches();
    }
}

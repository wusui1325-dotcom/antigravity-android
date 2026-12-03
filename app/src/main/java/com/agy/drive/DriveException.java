package com.agy.drive;

/** Drive failure with a stable code the bridge maps to Traditional Chinese. */
public final class DriveException extends Exception {

    public final String code;

    public DriveException(String code) {
        super(code);
        this.code = code == null ? "drive_error" : code;
    }

    public static DriveException of(String code) {
        return new DriveException(code);
    }
}

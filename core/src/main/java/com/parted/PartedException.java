package com.parted;

public final class PartedException extends Exception {
    public final String code;

    public PartedException(String code, String message) {
        super(message);
        this.code = code;
    }

    public PartedException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }
}

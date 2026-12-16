package com.feige.dts.admin.util;


import java.io.PrintWriter;
import java.io.StringWriter;

public class FeigeException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private ErrorCode errorCode;

    public FeigeException(ErrorCode errorCode, String errorMessage) {
        super(errorCode.toString() + " - " + errorMessage);
        this.errorCode = errorCode;
    }

    private FeigeException(ErrorCode errorCode, String errorMessage, Throwable cause) {
        super(errorCode.toString() + " - " + getMessage(errorMessage) + " - " + getMessage(cause), cause);

        this.errorCode = errorCode;
    }

    public static FeigeException asFeigeException(ErrorCode errorCode, String message) {
        return new FeigeException(errorCode, message);
    }

    public static FeigeException asFeigeException(ErrorCode errorCode, String message, Throwable cause) {
        if (cause instanceof FeigeException) {
            return (FeigeException) cause;
        }
        return new FeigeException(errorCode, message, cause);
    }

    public static FeigeException asFeigeException(ErrorCode errorCode, Throwable cause) {
        if (cause instanceof FeigeException) {
            return (FeigeException) cause;
        }
        return new FeigeException(errorCode, getMessage(cause), cause);
    }

    public ErrorCode getErrorCode() {
        return this.errorCode;
    }

    private static String getMessage(Object obj) {
        if (obj == null) {
            return "";
        }

        if (obj instanceof Throwable) {
            StringWriter str = new StringWriter();
            PrintWriter pw = new PrintWriter(str);
            ((Throwable) obj).printStackTrace(pw);
            return str.toString();
            // return ((Throwable) obj).getMessage();
        } else {
            return obj.toString();
        }
    }
}

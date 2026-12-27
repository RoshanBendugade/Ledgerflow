package com.roshan.ledgerflow.refund;

public class RefundValidationException extends RuntimeException {

    private final String code;

    public RefundValidationException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}

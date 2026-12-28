package com.campusslot.common;

import org.springframework.http.HttpStatus;

import java.util.Collections;
import java.util.Map;

public class ApiErrorException extends RuntimeException {
    private final HttpStatus status;
    private final ErrorCode code;
    private final Map<String, Object> details;

    public ApiErrorException(HttpStatus status, ErrorCode code, String message) {
        this(status, code, message, Collections.emptyMap());
    }

    public ApiErrorException(HttpStatus status, ErrorCode code, String message, Map<String, Object> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details == null ? Collections.emptyMap() : details;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public ErrorCode getCode() {
        return code;
    }

    public Map<String, Object> getDetails() {
        return details;
    }
}

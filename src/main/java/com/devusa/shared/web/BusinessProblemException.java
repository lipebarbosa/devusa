package com.devusa.shared.web;

import java.net.URI;
import java.util.Collections;
import java.util.Map;

import org.springframework.http.HttpStatus;

public class BusinessProblemException extends RuntimeException {

    private final HttpStatus status;
    private final String title;
    private final String code;
    private final URI type;
    private final Map<String, Object> properties;

    public BusinessProblemException(
            HttpStatus status,
            String title,
            String code,
            URI type,
            String detail,
            Map<String, Object> properties
    ) {
        super(detail);
        this.status = status;
        this.title = title;
        this.code = code;
        this.type = type;
        this.properties = properties != null ? Map.copyOf(properties) : Collections.emptyMap();
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getTitle() {
        return title;
    }

    public String getCode() {
        return code;
    }

    public URI getType() {
        return type;
    }

    public Map<String, Object> getProperties() {
        return properties;
    }
}

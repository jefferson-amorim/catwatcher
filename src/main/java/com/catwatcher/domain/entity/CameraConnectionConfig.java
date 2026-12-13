package com.catwatcher.domain.entity;

import java.util.Map;

/**
 * A camera's connection data, agnostic of how the adapter interprets it.
 * The {@code vendor} field is the only coupling with the adapter factory
 * (ver {@link com.catwatcher.infrastructure.factory.CameraAdapterFactory}).
 */
public record CameraConnectionConfig(
        String vendor,
        String ip,
        int port,
        String username,
        String password,
        Map<String, Object> extra
) {
    public Object extra(String key, Object defaultValue) {
        Object value = extra == null ? null : extra.get(key);
        return value != null ? value : defaultValue;
    }
}

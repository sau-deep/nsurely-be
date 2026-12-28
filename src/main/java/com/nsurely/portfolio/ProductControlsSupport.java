package com.nsurely.portfolio;

import java.util.Map;

/** Shared helper: native rows as camelCase maps. */
public final class ProductControlsSupport {

    private ProductControlsSupport() {
    }

    public static Map<String, Object> camel(Map<String, Object> row) {
        return ProductControls.camel(row);
    }
}

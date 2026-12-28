package com.roshan.ledgerflow.common;

import java.util.List;

public record PageResponse<T>(
        List<T> data,
        boolean hasMore,
        String nextCursor
) {
}

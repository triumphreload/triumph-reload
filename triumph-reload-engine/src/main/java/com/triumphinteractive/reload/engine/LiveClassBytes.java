package com.triumphinteractive.reload.engine;

import com.triumphinteractive.reload.agent.DefinedClassBytes;

final class LiveClassBytes {
    void committed(final Class<?> type, final byte[] bytes) {
        DefinedClassBytes.committed(type, bytes);
    }

    byte[] rollbackBytes(final Class<?> type) {
        return DefinedClassBytes.get(type).orElse(null);
    }
}

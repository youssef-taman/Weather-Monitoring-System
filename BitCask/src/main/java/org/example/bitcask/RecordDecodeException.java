package org.example.bitcask;

import java.io.IOException;

final class RecordDecodeException extends IOException {

    RecordDecodeException(String message) {
        super(message);
    }
}

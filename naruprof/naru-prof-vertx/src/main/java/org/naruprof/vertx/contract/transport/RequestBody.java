package org.naruprof.vertx.contract.transport;

import java.nio.ByteBuffer;
import java.util.concurrent.Flow;

@FunctionalInterface
public interface RequestBody extends Flow.Publisher<ByteBuffer> {
}

package org.naruprof.vertx.contract.transport;

import java.nio.ByteBuffer;
import java.util.concurrent.Flow;

@FunctionalInterface
public interface ResponseBody extends Flow.Publisher<ByteBuffer> {
}

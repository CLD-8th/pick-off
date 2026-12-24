package io.pickoff.app.match.service;

import io.pickoff.app.common.db.DatabaseBusyException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/** 이미 실행 중인 공개 조회만 공유한다. 완료된 응답은 보관하지 않는다. */
final class InFlightReads<K, V> {
    private final ConcurrentMap<K, CompletableFuture<V>> running = new ConcurrentHashMap<>();

    V read(K key, Supplier<V> lookup) {
        var result = new CompletableFuture<V>();
        var active = running.putIfAbsent(key, result);
        if (active != null) return await(active);

        try {
            V value;
            try {
                // 첫 요청의 스레드에서 실행해 DB 접근 역할을 보존한다.
                value = lookup.get();
            } finally {
                // 완료를 알리기 전에 다음 요청이 새 조회를 시작할 수 있게 한다.
                running.remove(key, result);
            }
            result.complete(value);
            return value;
        } catch (RuntimeException | Error failure) {
            result.completeExceptionally(failure);
            throw failure;
        }
    }

    private V await(CompletableFuture<V> active) {
        try {
            return active.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new DatabaseBusyException();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException cause) throw cause;
            if (failure.getCause() instanceof Error cause) throw cause;
            throw new IllegalStateException("공개 조회가 실패했습니다.", failure.getCause());
        }
    }
}

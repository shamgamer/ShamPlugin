package dev.shoam.streaks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

final class AsyncBatchResolver {

    static final int LOOKUP_TIMEOUT_SECONDS = 15;

    // Never time out the provider's shared future or a command dispatch already in progress.
    static <T> CompletableFuture<T> bounded(CompletableFuture<T> lookup) {
        return lookup.copy().orTimeout(LOOKUP_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
    }

    private AsyncBatchResolver() {
    }

    static <T, R> CompletableFuture<List<R>> resolveInBatches(
            List<T> values,
            int batchSize,
            Function<T, CompletableFuture<R>> resolver) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be positive");
        }

        List<R> results = new ArrayList<>(Collections.nCopies(values.size(), null));
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int start = 0; start < values.size(); start += batchSize) {
            int batchStart = start;
            int batchEnd = Math.min(values.size(), start + batchSize);
            chain = chain.thenCompose(ignored -> {
                List<CompletableFuture<R>> batch = new ArrayList<>(batchEnd - batchStart);
                for (int i = batchStart; i < batchEnd; i++) {
                    batch.add(resolver.apply(values.get(i)));
                }
                return CompletableFuture.allOf(batch.toArray(CompletableFuture[]::new))
                        .thenRun(() -> {
                            for (int i = 0; i < batch.size(); i++) {
                                results.set(batchStart + i, batch.get(i).join());
                            }
                        });
            });
        }
        return chain.thenApply(ignored -> results);
    }
}
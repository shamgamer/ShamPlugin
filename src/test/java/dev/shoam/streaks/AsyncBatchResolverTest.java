package dev.shoam.streaks;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class AsyncBatchResolverTest {

    @Test
    void resolvesValuesInBoundedBatchesAndPreservesInputOrder() {
        List<CompletableFuture<Integer>> pending = new ArrayList<>();
        CompletableFuture<List<Integer>> resolved = AsyncBatchResolver.resolveInBatches(
                List.of(4, 3, 2, 1, 0),
                2,
                value -> {
                    CompletableFuture<Integer> future = new CompletableFuture<>();
                    pending.add(future);
                    return future.thenApply(ignored -> value);
                });

        assertEquals(2, pending.size());
        assertFalse(resolved.isDone());
        pending.get(0).complete(null);
        pending.get(1).complete(null);

        assertEquals(4, pending.size());
        pending.get(2).complete(null);
        pending.get(3).complete(null);
        assertEquals(5, pending.size());
        pending.get(4).complete(null);

        assertEquals(List.of(4, 3, 2, 1, 0), resolved.join());
    }
}
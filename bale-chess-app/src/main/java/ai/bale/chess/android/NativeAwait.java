package ai.bale.chess.android;

import ai.bale.proxy.NativeContinuation;
import java.util.concurrent.CompletableFuture;
import kotlin.ResultKt;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.EmptyCoroutineContext;

/** Reuses the repository's Kotlin continuation bridge from Java without
 * blocking a JNI callback thread. */
final class NativeAwait {
    private NativeAwait() {}
    static <T> NativeContinuation<T> continuation(CompletableFuture<T> result) {
        return new NativeContinuation<>(new Continuation<T>() {
            @Override public CoroutineContext getContext() { return EmptyCoroutineContext.INSTANCE; }
            @Override @SuppressWarnings("unchecked") public void resumeWith(Object value) {
                try { ResultKt.throwOnFailure(value); result.complete((T)value); }
                catch (Throwable t) { result.completeExceptionally(t); }
            }
        });
    }
}

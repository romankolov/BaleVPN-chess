package ai.bale.chess.android;

import ai.bale.chess.contacts.Callability;
import ai.bale.chess.contacts.ContactSource;
import ai.bale.chess.contacts.EntityKind;
import ai.bale.proxy.bale.BaleSignalingNative;
import ai.bale.proxy.bale.NativeContactEntry;
import ai.bale.proxy.bale.NativeContactEntryPage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * JNI {@link ContactSource} backed by the Bale users RPC.
 *
 * <p>Only decoded wire metadata is passed on: {@code kind} comes from the JNI
 * layer (a users RPC decodes users, unresolved peers stay {@code UNKNOWN}), and
 * callability is derived from the private-peer identity material by the native
 * side. A missing access hash is reported as {@code MISSING_ACCESS_HASH}, never
 * inferred from a display name.
 */
public final class NativeContactSource implements ContactSource {
    private static final long TIMEOUT_SECONDS = 30;

    private final long signalingHandle;

    public NativeContactSource(long signalingHandle) {
        if (signalingHandle == 0L) throw new IllegalArgumentException("signaling handle required");
        this.signalingHandle = signalingHandle;
    }

    @Override
    public Page fetch(String cursor, int limit) throws Exception {
        CompletableFuture<NativeContactEntryPage> future = new CompletableFuture<>();
        try {
            BaleSignalingNative.nativeListContactEntries(signalingHandle, null, cursor, limit,
                    NativeAwait.continuation(future));
        } catch (RuntimeException | LinkageError failure) {
            // A missing/older .so must surface as a load failure, not a silent
            // empty contact list.
            throw new IOException("native contacts unavailable", failure);
        }
        NativeContactEntryPage page = future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (page == null) throw new IOException("contacts unavailable");
        List<RawContact> rows = new ArrayList<>();
        NativeContactEntry[] entries = page.getEntries();
        if (entries != null) {
            for (NativeContactEntry entry : entries) {
                if (entry == null) continue;
                boolean user = "USER".equals(entry.getKind());
                boolean callable = entry.getCallable();
                Callability callability = callable ? Callability.CALLABLE
                        : user ? Callability.NOT_CALLABLE : Callability.UNKNOWN;
                rows.add(new RawContact(entry.getPeerId(), entry.getDisplayName(),
                        user ? EntityKind.USER : EntityKind.UNKNOWN,
                        user && callable, callability, entry.getReason()));
            }
        }
        return new Page(rows, page.getNextCursor());
    }
}

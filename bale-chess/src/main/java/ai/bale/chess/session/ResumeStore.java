package ai.bale.chess.session;

import ai.bale.chess.chess.GameServer;
import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/** In-memory host-owned unfinished games. Entries are bound to the peer ID
 * authenticated by the call layer; never use a self-asserted wire ID here.
 * Caller retains this store across calls. Entries are consumed on resume. */
public final class ResumeStore {
    private final Map<String,Entry> games=new HashMap<>();
    private final long windowMillis;
    private final LongSupplier clock;
    public ResumeStore() { this(Duration.ofMinutes(10),System::currentTimeMillis); }
    public ResumeStore(Duration window,LongSupplier clock) {
        this.windowMillis=Objects.requireNonNull(window).toMillis();
        if(windowMillis<=0) throw new IllegalArgumentException("positive window required");
        this.clock=Objects.requireNonNull(clock);
    }
    public synchronized void save(String authenticatedPeer,GameServer game) {
        Objects.requireNonNull(authenticatedPeer);Objects.requireNonNull(game);purge();
        if(!game.isGameOver()) games.put(game.gameId(),new Entry(authenticatedPeer,game,clock.getAsLong()));
    }
    /** Removes any stored game with this id (e.g. it ended on the host). */
    public synchronized void discard(String gameId) {
        if (gameId != null) games.remove(gameId);
    }
    public synchronized GameServer take(String authenticatedPeer,String gameId) {
        purge();Entry e=games.get(gameId);
        if(e==null || !e.peer.equals(authenticatedPeer) || e.game.isGameOver()) return null;
        games.remove(gameId);return e.game;
    }
    private void purge() {
        long now=clock.getAsLong();Iterator<Entry> it=games.values().iterator();
        while(it.hasNext()){Entry e=it.next();if(now<e.savedAt || now-e.savedAt>=windowMillis)it.remove();}
    }
    private static final class Entry {
        final String peer;final GameServer game;final long savedAt;
        Entry(String peer,GameServer game,long savedAt){this.peer=peer;this.game=game;this.savedAt=savedAt;}
    }
}

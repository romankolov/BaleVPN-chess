package ai.bale.chess.session;

/** Authentication/identity port. The Android implementation delegates to the
 *  existing Bale auth/token store; no tokens are exposed to the core. */
public interface AuthPort {
    AuthUser currentUser();
    boolean isAuthenticated();
}

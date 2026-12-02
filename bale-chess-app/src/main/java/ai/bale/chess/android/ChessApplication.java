package ai.bale.chess.android;

import android.app.Application;

/**
 * Owns the process-scoped {@link AppContainer} so an active call survives
 * activity recreation (rotation) and brief backgrounding. The UI is a pure
 * consumer of container callbacks.
 */
public final class ChessApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        // Connects with the stored Bale session, if any, on a worker thread.
        AppContainer.get(this).start();
    }
}

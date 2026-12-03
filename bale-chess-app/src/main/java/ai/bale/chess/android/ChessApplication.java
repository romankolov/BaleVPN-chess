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
        // Record crashes before anything else starts, so a failure during
        // startup is visible on the next launch.
        CrashLog.install(this);
        // Connects with the stored Bale session, if any, on a worker thread.
        AppContainer.get(this).start();
    }
}

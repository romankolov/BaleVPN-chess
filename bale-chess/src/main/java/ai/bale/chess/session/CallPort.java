package ai.bale.chess.session;

import ai.bale.chess.transport.ReliableChannel;

import java.util.concurrent.CompletableFuture;

/** Narrow call/signaling port. The Android adapter maps this to
 *  ClientTunnelManager/ServerTunnelManager and SessionEvent. It must preserve
 *  private-peer calls and the native strict Connected/terminal pairing. */
public interface CallPort {
    PlaceCallResult placeCall(String peerId) throws Exception;
    void discardCall(String peerId);
    void setCallListener(CallListener listener);
    void setAdmissionHandler(AdmissionHandler handler);

    enum PlaceCallResult {
        OK,
        REJECTED,
        NO_PEER,
        NOT_AUTHENTICATED,
        TRANSPORT
    }

    enum AdmissionDecision {
        ACCEPT,
        REJECT,
        SILENTLY_IGNORE
    }

    interface AdmissionHandler {
        /** May complete later, after the user taps Accept/Decline. */
        CompletableFuture<AdmissionDecision> decide(String peerId, String displayName);
    }

    interface CallListener {
        default void onConnected(String peerId, ReliableChannel channel) {}
        default void onDisconnected(String peerId, String reason) {}
        default void onFailed(String peerId, PlaceCallResult reason) {}
    }
}

package ai.bale.chess;

import ai.bale.chess.chess.GameServer;
import ai.bale.chess.model.*;
import ai.bale.chess.session.SnapshotValidator;
import org.junit.Test;
import static org.junit.Assert.*;

public class SnapshotValidatorTest {
    private static GameSnapshot withResult(GameSnapshot s, boolean over, Winner winner, ResultReason reason) {
        return new GameSnapshot(s.gameId(),s.fen(),s.ply(),s.lastMoveUci(),s.turn(),s.inCheck(),over,winner,reason,
                s.moveHistoryUci(),s.stateHash(),s.chatCursor(),s.hostColor(),s.whiteName(),s.blackName());
    }
    private static void invalid(GameSnapshot s) {
        try { SnapshotValidator.validate(s,PlayerColor.WHITE); fail("accepted invalid snapshot"); }
        catch (IllegalArgumentException expected) { }
    }
    @Test public void validatesBoardAndExternalOutcomes() {
        GameServer server=new GameServer("id",PlayerColor.BLACK,"host","joiner");
        GameSnapshot initial=server.snapshot();SnapshotValidator.validate(initial,PlayerColor.WHITE);
        invalid(withResult(initial,false,Winner.WHITE,null));
        invalid(withResult(initial,true,Winner.DRAW,ResultReason.RESIGNATION));
        invalid(withResult(initial,true,Winner.WHITE,ResultReason.CHECKMATE));
        invalid(withResult(initial,true,Winner.WHITE,ResultReason.DRAW_AGREEMENT));
        server.resign(PlayerColor.WHITE);SnapshotValidator.validate(server.snapshot(),PlayerColor.WHITE);
        SnapshotValidator.validate(withResult(initial,true,Winner.DRAW,ResultReason.DRAW_AGREEMENT),PlayerColor.WHITE);
    }
    @Test public void checkmateCannotBeFalsified() {
        GameServer server=new GameServer("id",PlayerColor.BLACK,"host","joiner");
        String[] moves={"f2f3","e7e5","g2g4","d8h4"};
        for(int i=0;i<moves.length;i++) assertTrue(server.applyMove(i%2==0?PlayerColor.WHITE:PlayerColor.BLACK,i+1,moves[i],null,null).accepted());
        GameSnapshot mate=server.snapshot();SnapshotValidator.validate(mate,PlayerColor.WHITE);
        invalid(withResult(mate,false,Winner.NONE,null));
        invalid(withResult(mate,true,Winner.WHITE,ResultReason.CHECKMATE));
        invalid(withResult(mate,true,Winner.DRAW,ResultReason.DRAW_AGREEMENT));
    }
}

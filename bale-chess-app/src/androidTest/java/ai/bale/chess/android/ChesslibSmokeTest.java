package ai.bale.chess.android;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;
import ai.bale.chess.chess.GameServer;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.model.ResultReason;
import static org.junit.Assert.*;

/** Real Android runtime smoke test; only counts as evidence when run on a device. */
@RunWith(AndroidJUnit4.class)
public class ChesslibSmokeTest {
    @Test public void playsFullGame() {
        GameServer game=new GameServer("android-smoke",PlayerColor.BLACK,"host","joiner");
        String[] moves={"f2f3","e7e5","g2g4","d8h4"};
        for(int i=0;i<moves.length;i++)
            assertTrue(game.applyMove(i%2==0?PlayerColor.WHITE:PlayerColor.BLACK,i+1,moves[i],null,null).accepted());
        assertEquals(ResultReason.CHECKMATE,game.snapshot().reason());
    }
}

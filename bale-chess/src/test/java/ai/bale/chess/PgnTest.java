package ai.bale.chess;

import ai.bale.chess.chess.GameServer;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.model.ResultReason;
import org.junit.Test;

import java.time.LocalDate;

import static org.junit.Assert.*;

/** PGN is display/export only; move text comes from chesslib's SAN writer. */
public class PgnTest {
    private static void move(GameServer server, PlayerColor color, String uci) {
        assertTrue(server.applyMove(color, server.snapshot().ply() + 1, uci, null, null).accepted());
    }

    @Test public void checkmatePgnHasRosterSanAndResult() {
        GameServer server = new GameServer("g-1", PlayerColor.BLACK, "Host", "Joiner");
        move(server, PlayerColor.WHITE, "f2f3");
        move(server, PlayerColor.BLACK, "e7e5");
        move(server, PlayerColor.WHITE, "g2g4");
        move(server, PlayerColor.BLACK, "d8h4");
        assertEquals(ResultReason.CHECKMATE, server.snapshot().reason());

        String pgn = server.pgn(LocalDate.of(2026, 12, 2));
        assertTrue(pgn, pgn.contains("[Event \"Bale Chess\"]"));
        assertTrue(pgn, pgn.contains("[Site \"Bale call\"]"));
        assertTrue(pgn, pgn.contains("[Date \"2026.12.02\"]"));
        assertTrue(pgn, pgn.contains("[White \"Joiner\"]"));
        assertTrue(pgn, pgn.contains("[Black \"Host\"]"));
        assertTrue(pgn, pgn.contains("[Result \"0-1\"]"));
        assertTrue(pgn, pgn.contains("[Termination \"normal\"]"));
        assertTrue(pgn, pgn.contains("[GameId \"g-1\"]"));
        assertTrue(pgn, pgn.contains("[PlyCount \"4\"]"));
        assertTrue(pgn, pgn.contains("1. f3 e5 2. g4 Qh4# 0-1"));
    }

    @Test public void resignationAndDrawUseCorrectTags() {
        GameServer resigned = new GameServer("g", PlayerColor.BLACK, "Host", "Joiner");
        resigned.resign(PlayerColor.WHITE);
        assertTrue(resigned.pgn(LocalDate.of(2026, 1, 1)).contains("[Result \"0-1\"]"));

        GameServer drawn = new GameServer("g", PlayerColor.BLACK, "Host", "Joiner");
        drawn.agreeDraw();
        String pgn = drawn.pgn(LocalDate.of(2026, 1, 1));
        assertTrue(pgn, pgn.contains("[Result \"1/2-1/2\"]"));
        assertTrue(pgn, pgn.contains("1/2-1/2"));
    }

    @Test public void ongoingGameUsesUnterminatedResult() {
        GameServer server = new GameServer("g", PlayerColor.BLACK, "Host", "Joiner");
        String pgn = server.pgn(LocalDate.of(2026, 1, 1));
        assertTrue(pgn, pgn.contains("[Result \"*\"]"));
        assertTrue(pgn, pgn.contains("[Termination \"unterminated\"]"));
    }

    @Test public void nameQuotesAreEscaped() {
        GameServer server = new GameServer("g", PlayerColor.BLACK, "Ho\"st", "J\\oiner");
        GameSnapshot snapshot = server.snapshot();
        String pgn = ai.bale.chess.chess.Pgn.export(snapshot, LocalDate.of(2026, 1, 1));
        assertTrue(pgn, pgn.contains("[Black \"Ho\\\"st\"]"));
        assertTrue(pgn, pgn.contains("[White \"J\\\\oiner\"]"));
    }
}

package ai.bale.chess.chess;

import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.ResultReason;
import ai.bale.chess.model.Winner;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/** PGN export. Move text comes from chesslib's {@code MoveList.toSan...}
 *  conversion; this class only adds the seven-tag roster required by PGN and
 *  maps the session result to PGN result/termination strings. */
public final class Pgn {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy.MM.dd");

    private Pgn() {}

    public static String export(GameSnapshot snapshot, LocalDate date) {
        if (snapshot == null) throw new IllegalArgumentException("snapshot required");
        String result = resultTag(snapshot);
        String termination = terminationTag(snapshot);
        StringBuilder pgn = new StringBuilder(512);
        tag(pgn, "Event", "Bale Chess");
        tag(pgn, "Site", "Bale call");
        tag(pgn, "Date", date == null ? "????.??.??" : DATE.format(date));
        tag(pgn, "Round", "-");
        tag(pgn, "White", snapshot.whiteName());
        tag(pgn, "Black", snapshot.blackName());
        tag(pgn, "Result", result);
        tag(pgn, "Termination", termination);
        tag(pgn, "Variant", "Standard");
        tag(pgn, "GameId", snapshot.gameId());
        tag(pgn, "PlyCount", Integer.toString(snapshot.ply()));
        pgn.append('\n');
        ChessGame replay = new ChessGame();
        for (String uci : snapshot.moveHistoryUci()) replay.applyUci(uci);
        String moves = replay.sanWithMoveNumbers();
        if (!moves.isEmpty()) pgn.append(moves).append(' ');
        pgn.append(result).append('\n');
        return pgn.toString();
    }

    public static String resultTag(GameSnapshot snapshot) {
        Winner winner = snapshot.winner();
        if (!snapshot.gameOver() || winner == Winner.NONE) return "*";
        if (winner == Winner.DRAW) return "1/2-1/2";
        return winner == Winner.WHITE ? "1-0" : "0-1";
    }

    private static String terminationTag(GameSnapshot snapshot) {
        if (!snapshot.gameOver()) return "unterminated";
        ResultReason reason = snapshot.reason();
        if (reason == null) return "normal";
        switch (reason) {
            case ABANDONED: return "abandoned";
            case CHECKMATE:
            case RESIGNATION:
            case STALEMATE:
            case THREEFOLD_REPETITION:
            case FIFTY_MOVE_RULE:
            case INSUFFICIENT_MATERIAL:
            case DRAW_AGREEMENT:
                return "normal";
            default: return "normal";
        }
    }

    private static void tag(StringBuilder pgn, String name, String value) {
        pgn.append('[').append(name).append(" \"").append(escape(value)).append("\"]\n");
    }

    private static String escape(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }
}

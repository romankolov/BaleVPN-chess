package ai.bale.chess.chess;

import ai.bale.chess.model.PlayerColor;
import com.github.bhlangonijr.chesslib.Board;
import com.github.bhlangonijr.chesslib.Piece;
import com.github.bhlangonijr.chesslib.Side;
import com.github.bhlangonijr.chesslib.move.Move;
import com.github.bhlangonijr.chesslib.move.MoveConversionException;
import com.github.bhlangonijr.chesslib.move.MoveList;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Small chesslib adapter. All rules, move generation, legality and draw
 *  detection are delegated to chesslib; this class only adds protocol-friendly
 *  UCI/FEN/SAN plumbing and an immutable move history. */
public final class ChessGame {
    public static final String STANDARD_FEN =
            "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";

    private final Board board;
    private String initialFen;
    private final List<Move> moves = new ArrayList<>();
    private final List<String> historyUci = new ArrayList<>();

    public ChessGame() {
        this(STANDARD_FEN);
    }

    public ChessGame(String fen) {
        this.board = new Board();
        board.loadFromFen(fen);
        this.initialFen = board.getFen();
    }

    private ChessGame(Board board, String initialFen, List<Move> moves, List<String> historyUci) {
        this.board = board;
        this.initialFen = initialFen;
        this.moves.addAll(moves);
        this.historyUci.addAll(historyUci);
    }

    public ChessGame copy() {
        return new ChessGame(board.clone(), initialFen, moves, historyUci);
    }

    public String fen() {
        return board.getFen();
    }

    public int ply() {
        return historyUci.size();
    }

    public String lastMoveUci() {
        return historyUci.isEmpty() ? null : historyUci.get(historyUci.size() - 1);
    }

    public List<String> historyUci() {
        return Collections.unmodifiableList(new ArrayList<>(historyUci));
    }

    public PlayerColor turn() {
        return PlayerColor.fromSide(board.getSideToMove());
    }

    public boolean inCheck() {
        return board.isKingAttacked();
    }

    public String stateHash() {
        return stateHash(board);
    }

    public static String stateHash(Board board) {
        return Long.toUnsignedString(board.getZobristKey());
    }

    /** Parse and validate the protocol's UCI form. The accepted grammar is
     *  exactly four squares plus an optional explicit q/r/b/n promotion. SAN
     *  is never accepted here. */
    public static Move parseUci(String uci, Side side) {
        if (uci == null || (uci.length() != 4 && uci.length() != 5)) {
            throw new IllegalArgumentException("UCI move must be 4 or 5 characters");
        }
        for (int i = 0; i < 4; i++) {
            char c = uci.charAt(i);
            if ((i % 2 == 0 && (c < 'a' || c > 'h'))
                    || (i % 2 == 1 && (c < '1' || c > '8'))) {
                throw new IllegalArgumentException("bad UCI square: " + uci);
            }
        }
        if (uci.length() == 5 && "qrbn".indexOf(uci.charAt(4)) < 0) {
            throw new IllegalArgumentException("promotion must be one of q/r/b/n");
        }
        return new Move(uci, side);
    }

    /** Returns a legal-move check result without mutating the position. */
    public MoveValidation validateUci(String uci) {
        final Move parsed;
        try {
            parsed = parseUci(uci, board.getSideToMove());
        } catch (IllegalArgumentException ex) {
            return MoveValidation.illegal(ex.getMessage());
        }
        Move matched = null;
        boolean missingPromotion = false;
        for (Move legal : board.legalMoves()) {
            if (legal.getFrom() == parsed.getFrom() && legal.getTo() == parsed.getTo()) {
                if (legal.getPromotion() != Piece.NONE) {
                    if (parsed.getPromotion() == Piece.NONE) missingPromotion = true;
                    if (legal.getPromotion() == parsed.getPromotion()) matched = legal;
                } else if (parsed.getPromotion() == Piece.NONE) {
                    matched = legal;
                }
            }
        }
        if (matched == null) {
            return missingPromotion
                    ? MoveValidation.badPromotion("promotion piece must be explicit (q/r/b/n)")
                    : MoveValidation.illegal("not a legal move in the current position");
        }
        // Belt and braces: chesslib's full-validation entry point is the
        // authority even after matching the legalMoves() list.
        if (!board.isMoveLegal(matched, true)) {
            return MoveValidation.illegal("chesslib rejected full validation");
        }
        return MoveValidation.ok(matched);
    }

    /** Apply a move, mutating this instance. Callers that need all-or-nothing
     *  behaviour should apply to {@link #copy()} and swap on success. */
    public Move applyUci(String uci) {
        MoveValidation validation = validateUci(uci);
        if (!validation.ok()) throw new IllegalArgumentException(validation.message());
        Move move = validation.move();
        if (!board.doMove(move, true)) {
            throw new IllegalArgumentException("chesslib doMove(move,true) rejected move");
        }
        moves.add(move);
        historyUci.add(move.toString());
        return move;
    }

    public void loadFen(String fen) {
        board.loadFromFen(fen);
        initialFen = board.getFen();
        moves.clear();
        historyUci.clear();
    }

    public List<Move> legalMoves() {
        return Collections.unmodifiableList(new ArrayList<>(board.legalMoves()));
    }

    public List<String> legalMovesUci() {
        List<String> out = new ArrayList<>();
        for (Move move : board.legalMoves()) out.add(move.toString());
        return Collections.unmodifiableList(out);
    }

    /** SAN strings for display only; UCI remains authoritative. */
    public List<String> sanMoves() {
        MoveList list = new MoveList(initialFen);
        list.addAll(moves);
        try {
            String[] san = list.toSanArray();
            List<String> out = new ArrayList<>(san.length);
            Collections.addAll(out, san);
            return Collections.unmodifiableList(out);
        } catch (MoveConversionException ex) {
            return Collections.emptyList();
        }
    }

    /** Initial position of this game (used by welcome messages). */
    public String startFen() {
        return initialFen;
    }

    /** SAN with move numbers, e.g. {@code 1. e4 e5 2. Nf3}. Display/PGN only. */
    public String sanWithMoveNumbers() {
        MoveList list = new MoveList(initialFen);
        list.addAll(moves);
        try {
            return list.toSanWithMoveNumbers().trim();
        } catch (MoveConversionException ex) {
            return "";
        }
    }

    /** Automatic draw policy, matching chesslib's isDraw() semantics:
     *  threefold repetition and the fifty-move rule are applied without a
     *  player claim. Both peers run this identical code path via snapshots. */
    public PositionStatus status() {
        if (board.isMated()) {
            PlayerColor winner = PlayerColor.fromSide(board.getSideToMove().flip());
            return PositionStatus.gameOver(ai.bale.chess.model.Winner.of(winner),
                    ai.bale.chess.model.ResultReason.CHECKMATE);
        }
        if (board.isStaleMate()) {
            return PositionStatus.gameOver(ai.bale.chess.model.Winner.DRAW,
                    ai.bale.chess.model.ResultReason.STALEMATE);
        }
        if (board.isInsufficientMaterial()) {
            return PositionStatus.gameOver(ai.bale.chess.model.Winner.DRAW,
                    ai.bale.chess.model.ResultReason.INSUFFICIENT_MATERIAL);
        }
        if (board.isRepetition(3)) {
            return PositionStatus.gameOver(ai.bale.chess.model.Winner.DRAW,
                    ai.bale.chess.model.ResultReason.THREEFOLD_REPETITION);
        }
        if (board.getHalfMoveCounter() >= 100) {
            return PositionStatus.gameOver(ai.bale.chess.model.Winner.DRAW,
                    ai.bale.chess.model.ResultReason.FIFTY_MOVE_RULE);
        }
        return PositionStatus.ongoing();
    }

    public static final class MoveValidation {
        private final boolean ok;
        private final Move move;
        private final String code;
        private final String message;

        private MoveValidation(boolean ok, Move move, String code, String message) {
            this.ok = ok;
            this.move = move;
            this.code = code;
            this.message = message;
        }

        static MoveValidation ok(Move move) { return new MoveValidation(true, move, null, null); }
        static MoveValidation illegal(String message) {
            return new MoveValidation(false, null, "ILLEGAL_MOVE", message);
        }
        static MoveValidation badPromotion(String message) {
            return new MoveValidation(false, null, "BAD_PROMOTION", message);
        }

        public boolean ok() { return ok; }
        public Move move() { return move; }
        public String code() { return code; }
        public String message() { return message; }
    }
}

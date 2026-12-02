package ai.bale.chess.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import ai.bale.chess.model.PlayerColor;

import java.util.Collections;
import java.util.Set;

/**
 * Board renderer. Purely presentational: it draws a FEN position, the
 * selection, the legal-target markers and the last move, and reports square
 * taps. All chess logic (legality, promotion, turn order) lives in the core and
 * in {@link ai.bale.chess.android.ui.GamePresenter}.
 */
public final class ChessBoardView extends View {

    public interface OnSquareTap {
        void onSquareTapped(String square);
    }

    private static final String FILES = "abcdefgh";

    private final Paint light = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dark = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint highlight = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint target = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint capture = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint whitePiece = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint blackPiece = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint coords = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private String[] pieces = new String[64];
    private PlayerColor orientation = PlayerColor.WHITE;
    private String selected = "";
    private Set<String> targets = Collections.emptySet();
    private String lastMoveUci = "";
    private OnSquareTap tapListener;
    private float downX;
    private float downY;
    private boolean downOnBoard;

    public ChessBoardView(Context context) { this(context, null); }

    public ChessBoardView(Context context, AttributeSet attrs) {
        super(context, attrs);
        light.setColor(Color.rgb(238, 238, 210));
        dark.setColor(Color.rgb(118, 150, 86));
        highlight.setColor(Color.argb(120, 255, 235, 59));
        target.setColor(Color.argb(110, 30, 30, 30));
        capture.setColor(Color.argb(140, 200, 60, 60));
        whitePiece.setColor(Color.rgb(248, 248, 248));
        blackPiece.setColor(Color.rgb(28, 28, 28));
        outline.setColor(Color.rgb(40, 40, 40));
        outline.setStyle(Paint.Style.STROKE);
        coords.setColor(Color.rgb(70, 70, 70));
        coords.setTextAlign(Paint.Align.CENTER);
        setFocusable(true);
        setContentDescription("Chess board");
    }

    public void setTapListener(OnSquareTap listener) { this.tapListener = listener; }

    public void setOrientation(PlayerColor side) {
        orientation = side == null ? PlayerColor.WHITE : side;
        invalidate();
    }

    public PlayerColor orientation() { return orientation; }

    /** Renders the position. {@code fen} may be null before the first snapshot. */
    public void setPosition(String fen, PlayerColor side, String lastMove, String selectedSquare,
                            Set<String> legalTargets) {
        pieces = parse(fen);
        orientation = side == null ? PlayerColor.WHITE : side;
        lastMoveUci = lastMove == null ? "" : lastMove;
        selected = selectedSquare == null ? "" : selectedSquare;
        targets = legalTargets == null ? Collections.emptySet() : legalTargets;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = MeasureSpec.getSize(heightMeasureSpec);
        int side = Math.min(width, height);
        if (side <= 0) side = Math.min(getSuggestedMinimumWidth(), 640);
        setMeasuredDimension(resolveSize(side, widthMeasureSpec), resolveSize(side, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float square = Math.min(getWidth(), getHeight()) / 8f;
        float originX = (getWidth() - square * 8f) / 2f;
        float originY = (getHeight() - square * 8f) / 2f;
        whitePiece.setTextSize(square * 0.74f);
        blackPiece.setTextSize(square * 0.74f);
        whitePiece.setTextAlign(Paint.Align.CENTER);
        blackPiece.setTextAlign(Paint.Align.CENTER);
        coords.setTextSize(Math.max(10f, square * 0.2f));

        String lastFrom = lastMoveUci.length() >= 4 ? lastMoveUci.substring(0, 2) : "";
        String lastTo = lastMoveUci.length() >= 4 ? lastMoveUci.substring(2, 4) : "";

        for (int row = 0; row < 8; row++) {
            for (int col = 0; col < 8; col++) {
                int fileIndex = orientation == PlayerColor.WHITE ? col : 7 - col;
                int rankIndex = orientation == PlayerColor.WHITE ? 7 - row : row;
                String squareName = "" + FILES.charAt(fileIndex) + (rankIndex + 1);
                float left = originX + col * square;
                float top = originY + row * square;
                rect.set(left, top, left + square, top + square);

                boolean lightSquare = (fileIndex + rankIndex) % 2 == 1;
                canvas.drawRect(rect, lightSquare ? light : dark);

                if (squareName.equals(lastFrom) || squareName.equals(lastTo)) {
                    canvas.drawRect(rect, highlight);
                }
                if (squareName.equals(selected)) {
                    canvas.drawRect(rect, highlight);
                    outline.setStrokeWidth(Math.max(2f, square * 0.04f));
                    canvas.drawRect(rect, outline);
                }

                String piece = pieces[row * 8 + col];
                if (piece != null && !piece.isEmpty()) {
                    char symbol = piece.charAt(0);
                    boolean white = Character.isUpperCase(symbol);
                    String glyph = glyphFor(symbol);
                    float centerX = left + square / 2f;
                    float baseline = top + square * 0.5f
                            - (whitePiece.descent() + whitePiece.ascent()) / 2f;
                    if (white) {
                        blackPiece.setStyle(Paint.Style.STROKE);
                        blackPiece.setStrokeWidth(Math.max(1.5f, square * 0.025f));
                        canvas.drawText(glyph, centerX, baseline, blackPiece);
                        blackPiece.setStyle(Paint.Style.FILL);
                        canvas.drawText(glyph, centerX, baseline, whitePiece);
                    } else {
                        canvas.drawText(glyph, centerX, baseline, blackPiece);
                    }
                }

                if (targets.contains(squareName)) {
                    if (piece != null && !piece.isEmpty()) {
                        capture.setStyle(Paint.Style.STROKE);
                        capture.setStrokeWidth(Math.max(3f, square * 0.06f));
                        canvas.drawCircle(left + square / 2f, top + square / 2f,
                                square * 0.42f, capture);
                    } else {
                        canvas.drawCircle(left + square / 2f, top + square / 2f,
                                square * 0.14f, target);
                    }
                }

                if (row == 7) {
                    canvas.drawText(String.valueOf(rankIndex + 1), left + square * 0.5f,
                            top + square - square * 0.08f, coords);
                }
                if (col == 0) {
                    canvas.drawText(String.valueOf(FILES.charAt(fileIndex)), left + square * 0.14f,
                            top + square * 0.2f, coords);
                }
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX();
                downY = event.getY();
                downOnBoard = squareAt(downX, downY) != null;
                return downOnBoard;
            case MotionEvent.ACTION_UP:
                if (!downOnBoard) return false;
                downOnBoard = false;
                String square = squareAt(event.getX(), event.getY());
                if (square != null && square.equals(squareAt(downX, downY)) && tapListener != null) {
                    tapListener.onSquareTapped(square);
                    performClick();
                    return true;
                }
                return false;
            case MotionEvent.ACTION_CANCEL:
                downOnBoard = false;
                return false;
            default:
                return super.onTouchEvent(event);
        }
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    private String squareAt(float x, float y) {
        float square = Math.min(getWidth(), getHeight()) / 8f;
        if (square <= 0) return null;
        float originX = (getWidth() - square * 8f) / 2f;
        float originY = (getHeight() - square * 8f) / 2f;
        int col = (int) ((x - originX) / square);
        int row = (int) ((y - originY) / square);
        if (col < 0 || col > 7 || row < 0 || row > 7) return null;
        int fileIndex = orientation == PlayerColor.WHITE ? col : 7 - col;
        int rankIndex = orientation == PlayerColor.WHITE ? 7 - row : row;
        return "" + FILES.charAt(fileIndex) + (rankIndex + 1);
    }

    private static String[] parse(String fen) {
        String[] squares = new String[64];
        if (fen == null || fen.isEmpty()) return squares;
        int space = fen.indexOf(' ');
        String board = space < 0 ? fen : fen.substring(0, space);
        String[] ranks = board.split("/");
        if (ranks.length != 8) return squares;
        int index = 0;
        for (String rank : ranks) {
            for (int i = 0; i < rank.length() && index < 64; i++) {
                char symbol = rank.charAt(i);
                if (symbol >= '1' && symbol <= '8') {
                    int empty = symbol - '0';
                    for (int skip = 0; skip < empty && index < 64; skip++) squares[index++] = "";
                } else {
                    squares[index++] = String.valueOf(symbol);
                }
            }
        }
        return squares;
    }

    private static String glyphFor(char symbol) {
        switch (symbol) {
            case 'K': return "\u2654";
            case 'Q': return "\u2655";
            case 'R': return "\u2656";
            case 'B': return "\u2657";
            case 'N': return "\u2658";
            case 'P': return "\u2659";
            case 'k': return "\u265A";
            case 'q': return "\u265B";
            case 'r': return "\u265C";
            case 'b': return "\u265D";
            case 'n': return "\u265E";
            case 'p': return "\u265F";
            default: return "";
        }
    }
}

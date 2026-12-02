package ai.bale.chess.android;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;
import ai.bale.chess.chess.ChessGame;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import java.util.ArrayList;
import java.util.List;

/** Stateless with respect to chess rules: legal moves are from the core's
 * chesslib adapter. Host snapshots replace the displayed position. */
public final class ChessBoardView extends View {
    public interface MoveListener { void onMove(String uci); }
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    private GameSnapshot snapshot;
    private PlayerColor player;
    private MoveListener listener;
    private List<String> legal=List.of();
    private String selected;
    private final char[][] pieces=new char[8][8];
    public ChessBoardView(Context context){super(context);setContentDescription("Chess board");}
    public void setMoveListener(MoveListener listener){this.listener=listener;}
    public void setPosition(GameSnapshot snapshot,PlayerColor player){
        this.snapshot=snapshot;this.player=player;selected=null;
        for(char[] row:pieces)java.util.Arrays.fill(row,' ');
        if(snapshot!=null){
            String[] ranks=snapshot.fen().split(" ")[0].split("/");
            if(ranks.length!=8)throw new IllegalArgumentException("invalid FEN");
            for(int r=0;r<8;r++){int f=0;for(char c:ranks[r].toCharArray()){
                if(c>='1' && c<='8') f+=c-'0';else {if(f>=8)throw new IllegalArgumentException("invalid FEN rank");pieces[r][f++]=c;}
            }if(f!=8)throw new IllegalArgumentException("invalid FEN rank");}
            legal=new ChessGame(snapshot.fen()).legalMovesUci();
        } else legal=List.of();invalidate();
    }
    @Override protected void onMeasure(int widthSpec,int heightSpec){
        int w=MeasureSpec.getSize(widthSpec);int h=MeasureSpec.getSize(heightSpec);
        int size=MeasureSpec.getMode(heightSpec)==MeasureSpec.UNSPECIFIED?w:Math.min(w,h);
        setMeasuredDimension(size,size);
    }
    @Override protected void onDraw(Canvas canvas){
        super.onDraw(canvas);float cell=Math.min(getWidth(),getHeight())/8f;
        paint.setTextAlign(Paint.Align.CENTER);paint.setTextSize(cell*.75f);
        for(int y=0;y<8;y++)for(int x=0;x<8;x++){
            int f=player==PlayerColor.BLACK?7-x:x;int rank=player==PlayerColor.BLACK?y:7-y;
            String square=""+(char)('a'+f)+(char)('1'+rank);
            int color=((f+rank)&1)==0?Color.rgb(117,148,95):Color.rgb(235,235,208);
            if(snapshot!=null && snapshot.lastMoveUci()!=null && (snapshot.lastMoveUci().startsWith(square) || snapshot.lastMoveUci().substring(2,4).equals(square)))color=Color.rgb(205,190,90);
            if(square.equals(selected))color=Color.rgb(234,177,58);
            paint.setColor(color);canvas.drawRect(x*cell,y*cell,(x+1)*cell,(y+1)*cell,paint);
            if(selected!=null && legal.stream().anyMatch(m->m.startsWith(selected+square))){paint.setColor(0x66505050);canvas.drawCircle((x+.5f)*cell,(y+.5f)*cell,cell*.14f,paint);}
            char piece=pieces[7-rank][f];String glyph=glyph(piece);
            if(!glyph.isEmpty()){
                paint.setColor(Character.isUpperCase(piece)?Color.WHITE:Color.BLACK);
                paint.setShadowLayer(1.5f,0,0,Character.isUpperCase(piece)?Color.BLACK:Color.WHITE);
                canvas.drawText(glyph,(x+.5f)*cell,(y+.77f)*cell,paint);paint.clearShadowLayer();
            }
        }
    }
    private static String glyph(char c){switch(c){
        case 'K':return "♔";case 'Q':return "♕";case 'R':return "♖";case 'B':return "♗";case 'N':return "♘";case 'P':return "♙";
        case 'k':return "♚";case 'q':return "♛";case 'r':return "♜";case 'b':return "♝";case 'n':return "♞";case 'p':return "♟";default:return "";}}
    @Override public boolean onTouchEvent(MotionEvent event){
        if(event.getAction()!=MotionEvent.ACTION_UP)return true;
        if(snapshot==null || snapshot.gameOver() || player==null || snapshot.turn()!=player || listener==null)return true;
        float cell=Math.min(getWidth(),getHeight())/8f;int x=(int)(event.getX()/cell),y=(int)(event.getY()/cell);
        if(x<0||x>7||y<0||y>7)return true;
        int f=player==PlayerColor.BLACK?7-x:x;int rank=player==PlayerColor.BLACK?y:7-y;
        String square=""+(char)('a'+f)+(char)('1'+rank);
        if(selected!=null){List<String> matches=new ArrayList<>();for(String m:legal)if(m.startsWith(selected+square))matches.add(m);
            if(!matches.isEmpty()){
                selected=null;invalidate();
                if(matches.size()==1)listener.onMove(matches.get(0));
                else new AlertDialog.Builder(getContext()).setTitle("Choose promotion").setItems(new String[]{"Queen","Rook","Bishop","Knight"},(dialog,which)->{
                    char promotion="qrbn".charAt(which);for(String m:matches)if(m.length()==5 && m.charAt(4)==promotion){listener.onMove(m);break;}
                }).setNegativeButton("Cancel",null).show();
                return true;
            }
        }
        boolean canSelect=false;for(String m:legal)if(m.startsWith(square)){canSelect=true;break;}
        selected=canSelect?square:null;invalidate();performClick();return true;
    }
    @Override public boolean performClick(){super.performClick();return true;}
}

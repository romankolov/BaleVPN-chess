package ai.bale.chess.android;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import ai.bale.chess.contacts.Callability;
import ai.bale.chess.contacts.Contact;
import ai.bale.chess.contacts.ContactSource;
import ai.bale.chess.contacts.ContactsService;
import ai.bale.chess.contacts.EntityKind;
import ai.bale.proxy.LkManagerNative;
import ai.bale.proxy.bale.BaleAuthNative;
import ai.bale.proxy.bale.BaleSignalingNative;
import ai.bale.proxy.bale.NativeContactPage;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Development-only login and safe contact inspection. Online game wiring is
 * not complete; this screen deliberately never offers an unverified invite. */
public final class MainActivity extends Activity {
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private final Handler main=new Handler(Looper.getMainLooper());
    private LinearLayout content;
    private TextView message;
    private long signaling;
    private long incomingManager;
    private String transaction;
    private String selfId;
    private ContactsService contacts;
    private volatile boolean dead;
    private SharedPreferences prefs;
    private final BaleSignalingNative.JavaTokenStore store=new BaleSignalingNative.JavaTokenStore() {
        public byte[] load(){String token=prefs.getString("token",null);return token==null?null:token.getBytes(StandardCharsets.UTF_8);}
        public void save(byte[] bytes){prefs.edit().putString("token",new String(bytes,StandardCharsets.UTF_8)).apply();}
        public void clear(){prefs.edit().remove("token").apply();}
    };
    private final BaleSignalingNative.SignalingObserver observer=new BaleSignalingNative.SignalingObserver() {
        public void onAuthExpired(){store.clear();main.post(()->{if(!dead)login("Session expired. Please sign in again.");});}
        public void onProtocolObsolete(){main.post(()->status("Bale protocol needs an update."));}
        public void onCallEnded(String peerId,int reason){}
        public void onContactsChanged(){}
    };
    @Override public void onCreate(Bundle state){super.onCreate(state);prefs=getSharedPreferences("config",Context.MODE_PRIVATE);
        signaling=BaleSignalingNative.nativeCreate(store,observer);
        if(signaling==0){login("Could not initialize Bale signaling.");return;}
        incomingManager=LkManagerNative.nativeServerManager(signaling);
        if(incomingManager!=0) LkManagerNative.nativeSetAdmission(incomingManager,(peer,name)->2);
        if(store.load()==null)login(null);else connect();
    }
    private void screen(String title){
        ScrollView scroll=new ScrollView(this);content=new LinearLayout(this);content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(32,32,32,32);scroll.addView(content);setContentView(scroll);
        TextView header=new TextView(this);header.setText(title);header.setTextSize(24);content.addView(header);
        message=new TextView(this);message.setPadding(0,16,0,16);content.addView(message);
    }
    private void status(String text){if(!dead && message!=null)message.setText(text==null?"":text);}
    private EditText field(String hint,int type){EditText e=new EditText(this);e.setHint(hint);e.setInputType(type);content.addView(e);return e;}
    private Button button(String text,View.OnClickListener click){Button b=new Button(this);b.setText(text);b.setOnClickListener(click);content.addView(b);return b;}
    private void login(String info){
        screen("Bale Chess · development");status(info);
        TextView notice=new TextView(this);notice.setText("Online chess is not yet available in this build. Sign in to inspect your Bale contacts.");content.addView(notice);
        EditText phone=field("Phone number with country code",InputType.TYPE_CLASS_PHONE);
        button("Request sign-in code",v->{String value=phone.getText().toString().trim();phone.setText("");
            if(value.isEmpty()){status("Enter a phone number.");return;}status("Requesting code…");
            io.execute(()->{try {CompletableFuture<String> f=new CompletableFuture<>();
                BaleAuthNative.nativeStartPhoneAuth(value,NativeAwait.continuation(f));String raw=f.get(45,TimeUnit.SECONDS);
                if(raw==null || !raw.contains(":"))throw new IllegalStateException();
                transaction=raw.substring(0,raw.indexOf(':'));main.post(this::codeScreen);
            }catch(Exception ex){main.post(()->status("Could not request a code. Please try again."));}});
        });
    }
    private void codeScreen(){
        if(dead)return;screen("Enter sign-in code");EditText code=field("Code",InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        button("Sign in",v->{String entered=code.getText().toString().trim();code.setText("");status("Signing in…");
            io.execute(()->{try {CompletableFuture<String> f=new CompletableFuture<>();
                BaleAuthNative.nativeSubmitOtp(transaction,entered,NativeAwait.continuation(f));handleAuth(f.get(45,TimeUnit.SECONDS));
            }catch(Exception ex){main.post(()->status("Sign-in failed. Check the code and try again."));}});
        });
        button("Back",v->login(null));
    }
    private void handleAuth(String result){
        if(result!=null && result.startsWith("AUTH:")){store.save(result.substring(5).getBytes(StandardCharsets.UTF_8));transaction=null;main.post(this::connect);}
        else if(result!=null && result.startsWith("NEEDS_SIGNUP:")){transaction=result.substring("NEEDS_SIGNUP:".length());main.post(this::signup);}
        else main.post(()->status("Sign-in failed. Please try again."));
    }
    private void signup(){if(dead)return;screen("Create Bale account");EditText name=field("Display name",InputType.TYPE_CLASS_TEXT);
        button("Continue",v->{String n=name.getText().toString().trim();status("Creating account…");io.execute(()->{
            try{CompletableFuture<String> f=new CompletableFuture<>();BaleAuthNative.nativeSubmitSignupName(transaction,n,NativeAwait.continuation(f));handleAuth(f.get(45,TimeUnit.SECONDS));}
            catch(Exception ex){main.post(()->status("Could not create account."));}
        });});
    }
    private void connect(){
        screen("Connecting to Bale");status("Connecting…");
        io.execute(()->{try {
            CompletableFuture<Boolean> ready=new CompletableFuture<>();BaleSignalingNative.nativeConnect(signaling,NativeAwait.continuation(ready));
            if(!Boolean.TRUE.equals(ready.get(45,TimeUnit.SECONDS)))throw new IllegalStateException();
            // connect() expresses intent; it does not wait for the websocket
            // handshake or the asynchronously populated self identity.
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);selfId=null;
            while(!dead && System.nanoTime()<deadline && selfId==null) {
                if(BaleSignalingNative.nativeIsConnected(signaling)) {
                    CompletableFuture<String> who=new CompletableFuture<>();
                    BaleSignalingNative.nativeWhoami(signaling,NativeAwait.continuation(who));
                    selfId=who.get(5,TimeUnit.SECONDS);
                }
                if(selfId==null)Thread.sleep(250);
            }
            if(selfId==null || selfId.isEmpty())throw new IllegalStateException();
            contacts=new ContactsService(this::fetch,selfId,50,null);boolean loaded=contacts.refresh();
            main.post(()->{contactsScreen();if(!loaded)status("Could not load contacts. Try refresh.");});
        }catch(Exception ex){main.post(()->login("Could not connect. Check your connection or sign in again."));}});
    }
    private ContactSource.Page fetch(String cursor,int limit)throws Exception {
        CompletableFuture<NativeContactPage> f=new CompletableFuture<>();
        BaleSignalingNative.nativeListContacts(signaling,null,cursor,limit,NativeAwait.continuation(f));
        NativeContactPage page=f.get(45,TimeUnit.SECONDS);if(page==null)throw new IllegalStateException("contacts unavailable");
        List<ContactSource.RawContact> rows=new ArrayList<>();
        for(String id:page.getPeerIds()){
            String name=BaleSignalingNative.nativePeerDisplayName(signaling,id);
            rows.add(new ContactSource.RawContact(id,name==null?"Unverified contact":name,EntityKind.UNKNOWN,false,Callability.UNKNOWN,"NATIVE_METADATA_UNAVAILABLE"));
        }
        return new ContactSource.Page(rows,page.getNextCursor());
    }
    private void contactsScreen(){
        if(dead)return;screen("Your Bale contacts");
        status("Development build: contact eligibility and online chess are not wired yet. Contacts shown below cannot be invited.");
        List<Contact> rows=contacts.allContacts("");
        if(rows.isEmpty()){TextView empty=new TextView(this);empty.setText("No contacts loaded.");content.addView(empty);}
        for(Contact row:rows){TextView item=new TextView(this);item.setText(row.displayName()+" · eligibility unknown");item.setEnabled(false);item.setPadding(0,12,0,12);content.addView(item);}
        button("Refresh",v->{status("Loading contacts…");io.execute(()->{boolean ok=contacts.refresh();main.post(()->{contactsScreen();if(!ok)status("Unable to refresh contacts.");});});});
        if(!contacts.isExhausted())button("Load more",v->{status("Loading contacts…");io.execute(()->{boolean ok=contacts.loadMore();main.post(()->{contactsScreen();if(!ok)status("Unable to load contacts.");});});});
        button("Sign out",v->{store.clear();io.execute(()->{CompletableFuture<kotlin.Unit> f=new CompletableFuture<>();BaleSignalingNative.nativeSignOut(signaling,NativeAwait.continuation(f));});login("Signed out.");});
    }
    @Override public void onDestroy(){dead=true;if(incomingManager!=0)LkManagerNative.nativeServerDestroy(incomingManager);if(signaling!=0)BaleSignalingNative.nativeDestroy(signaling);io.shutdownNow();super.onDestroy();}
}

package ai.bale.chess.android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import ai.bale.chess.android.AppContainer.Connection;
import ai.bale.chess.android.ui.ContactsPresenter;
import ai.bale.chess.android.ui.GamePresenter;
import ai.bale.chess.chat.ChatMessage;
import ai.bale.chess.contacts.Contact;
import ai.bale.chess.contacts.ContactsService;
import ai.bale.chess.contacts.InviteCandidate;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.session.ChessSession;
import ai.bale.chess.session.IncomingInvitation;
import ai.bale.chess.session.MatchSession;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Single-activity Bale Chess UI: sign-in, contacts, board and chat.
 *
 * <p>Android pieces only live here and in the small adapters; every decision
 * (eligibility, legality, promotion, turn order, draw/rematch rules) comes from
 * the headless core through {@code AppContainer}. Rotation is safe because the
 * session lives in {@link ChessApplication}'s container.
 */
public final class ChessActivity extends Activity implements
        AppContainer.Listener,
        GamePresenter.Actions,
        GamePresenter.View,
        ContactsPresenter.Actions,
        ContactsPresenter.View {

    private static final int NOTIFICATION_PERMISSION_REQUEST = 41;

    private AppContainer app;
    private LinearLayout loginScreen;
    private LinearLayout contactsScreen;
    private LinearLayout gameScreen;
    private TextView topStatus;

    // login
    private EditText phoneInput;
    private EditText otpInput;
    private EditText nameInput;
    private Button requestCodeButton;
    private Button verifyButton;
    private Button createAccountButton;
    private TextView loginStatus;

    // contacts
    private EditText searchInput;
    private SwipeRefreshLayout swipe;
    private LinearLayout contactRows;
    private TextView contactsStatus;
    private Button loadMoreButton;
    private Button reconnectButton;

    // game
    private ChessBoardView board;
    private TextView gameStatus;
    private TextView connectionLabel;
    private TextView movesText;
    private ScrollView movesScroll;
    private TextView chatText;
    private ScrollView chatScroll;
    private EditText chatInput;
    private Button rematchButton;

    private ContactsPresenter contactsUi;
    private GamePresenter game;
    private MatchSession match;
    private String pendingTransaction = "";
    private String pendingPhone = "";
    private boolean signupPrompted;
    private AlertDialog incomingDialog;
    private AlertDialog promotionDialog;

    // ─── lifecycle ──────────────────────────────────────────────

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        app = AppContainer.get(this);
        buildUi();
        contactsUi = new ContactsPresenter(this, this);
        app.setListener(this);
        if (app.isAuthenticated()) {
            showContacts();
        } else if (app.hasStoredToken()) {
            showContacts();
            app.start();
        } else {
            showLogin();
        }
        onConnectionState(app.connection(), "");
        requestNotificationPermission();
        showLastCrashIfAny();
    }

    /**
     * Shows the trace recorded by {@link CrashLog} on the previous launch so a
     * device-side crash can be reported without an adb session.
     */
    private void showLastCrashIfAny() {
        final String trace = CrashLog.read(this);
        if (trace.isEmpty()) return;
        final TextView body = new TextView(this);
        body.setText(trace);
        body.setTextSize(10f);
        body.setTypeface(Typeface.MONOSPACE);
        body.setTextIsSelectable(true);
        int pad = dp(12);
        body.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);

        new AlertDialog.Builder(this)
                .setTitle("Previous launch crashed")
                .setView(scroll)
                .setPositiveButton("Copy", (dialog, which) -> {
                    copyToClipboard(trace);
                    CrashLog.clear(this);
                    toast("Crash report copied");
                })
                .setNegativeButton("Close", (dialog, which) -> {
                    // Keep the file so it can still be copied after the next
                    // launch; tap the title again if needed.
                    toast("Crash report kept — reopen the app to copy it");
                })
                .setNeutralButton("Open app", null)
                .show();
        setTopStatus("Previous launch crashed — open the report from the dialog");
    }

    private void copyToClipboard(String text) {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("Bale Chess crash", text));
    }

    @Override
    protected void onResume() {
        super.onResume();
        app.setListener(this);
        ChessSession session = app.session();
        if (session != null && session.match() != null
                && (session.state() == ChessSession.State.IN_GAME
                || session.state() == ChessSession.State.RECONNECTING)) {
            createGame(session.match());
        }
    }

    @Override
    protected void onDestroy() {
        app.setListener(null);
        if (incomingDialog != null) incomingDialog.dismiss();
        if (promotionDialog != null) promotionDialog.dismiss();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (gameScreen.getVisibility() == View.VISIBLE) {
            leaveGame();
            return;
        }
        super.onBackPressed();
    }

    // ─── UI construction ────────────────────────────────────────

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFFAFAFA);

        topStatus = new TextView(this);
        topStatus.setPadding(dp(12), dp(8), dp(12), dp(8));
        topStatus.setTextSize(13f);
        topStatus.setBackgroundColor(0xFF263238);
        topStatus.setTextColor(0xFFFFFFFF);
        topStatus.setText("Bale Chess");
        root.addView(topStatus, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        loginScreen = buildLoginScreen();
        contactsScreen = buildContactsScreen();
        gameScreen = buildGameScreen();
        root.addView(loginScreen, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(contactsScreen, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(gameScreen, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    private LinearLayout buildLoginScreen() {
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setPadding(dp(24), dp(24), dp(24), dp(24));

        TextView title = new TextView(this);
        title.setText("Sign in with Bale");
        title.setTextSize(22f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        screen.addView(title);

        TextView hint = new TextView(this);
        hint.setText("Chess runs over a normal Bale call. Sign in with your Bale "
                + "phone number; the app never stores the number or the SMS code.");
        hint.setTextSize(13f);
        hint.setPadding(0, dp(8), 0, dp(16));
        screen.addView(hint);

        phoneInput = new EditText(this);
        phoneInput.setHint("Phone number (+… )");
        phoneInput.setInputType(InputType.TYPE_CLASS_PHONE);
        screen.addView(phoneInput);

        requestCodeButton = new Button(this);
        requestCodeButton.setText("Send code");
        requestCodeButton.setOnClickListener(v -> startAuth());
        screen.addView(requestCodeButton);

        otpInput = new EditText(this);
        otpInput.setHint("SMS code");
        otpInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        otpInput.setVisibility(View.GONE);
        screen.addView(otpInput);

        verifyButton = new Button(this);
        verifyButton.setText("Verify");
        verifyButton.setVisibility(View.GONE);
        verifyButton.setOnClickListener(v -> submitOtp());
        screen.addView(verifyButton);

        nameInput = new EditText(this);
        nameInput.setHint("Your display name");
        nameInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        nameInput.setVisibility(View.GONE);
        screen.addView(nameInput);

        createAccountButton = new Button(this);
        createAccountButton.setText("Create account");
        createAccountButton.setVisibility(View.GONE);
        createAccountButton.setOnClickListener(v -> submitName());
        screen.addView(createAccountButton);

        loginStatus = new TextView(this);
        loginStatus.setPadding(0, dp(16), 0, 0);
        loginStatus.setTextSize(13f);
        screen.addView(loginStatus);

        return screen;
    }

    private LinearLayout buildContactsScreen() {
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setPadding(dp(12), dp(8), dp(12), dp(8));
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("Players");
        title.setTextSize(20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        reconnectButton = new Button(this);
        reconnectButton.setText("Reconnect");
        reconnectButton.setVisibility(View.GONE);
        reconnectButton.setOnClickListener(v -> {
            if (contactsUi != null) {
                contactsUi.clearError();
                contactsUi.setHint("Connecting to Bale…");
            }
            setTopStatus("Connecting to Bale…");
            app.retryConnect();
        });
        header.addView(reconnectButton);

        Button signOut = new Button(this);
        signOut.setText("Sign out");
        signOut.setOnClickListener(v -> app.signOut());
        header.addView(signOut);
        screen.addView(header);

        searchInput = new EditText(this);
        searchInput.setHint("Search contacts");
        searchInput.setInputType(InputType.TYPE_CLASS_TEXT);
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }

            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }

            @Override public void afterTextChanged(Editable s) {
                if (contactsUi != null) contactsUi.setQuery(s == null ? "" : s.toString());
            }
        });
        screen.addView(searchInput);

        contactsStatus = new TextView(this);
        contactsStatus.setPadding(dp(12), dp(4), dp(12), dp(4));
        contactsStatus.setTextSize(13f);
        screen.addView(contactsStatus);

        swipe = new SwipeRefreshLayout(this);
        ScrollView scroll = new ScrollView(this);
        contactRows = new LinearLayout(this);
        contactRows.setOrientation(LinearLayout.VERTICAL);
        contactRows.setPadding(dp(8), dp(4), dp(8), dp(8));
        scroll.addView(contactRows);
        swipe.addView(scroll);
        swipe.setOnRefreshListener(() -> {
            if (contactsUi != null) contactsUi.refresh();
        });
        screen.addView(swipe, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        loadMoreButton = new Button(this);
        loadMoreButton.setText("Load more");
        loadMoreButton.setOnClickListener(v -> {
            if (contactsUi != null) contactsUi.loadMore();
        });
        screen.addView(loadMoreButton);
        return screen;
    }

    private LinearLayout buildGameScreen() {
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setPadding(dp(12), dp(6), dp(12), dp(6));
        header.setGravity(Gravity.CENTER_VERTICAL);

        gameStatus = new TextView(this);
        gameStatus.setTextSize(14f);
        gameStatus.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(gameStatus, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        connectionLabel = new TextView(this);
        connectionLabel.setTextSize(12f);
        header.addView(connectionLabel);
        screen.addView(header);

        board = new ChessBoardView(this);
        screen.addView(board, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(dp(8), dp(4), dp(8), dp(4));

        Button drawButton = new Button(this);
        drawButton.setText("Draw");
        drawButton.setOnClickListener(v -> {
            if (game != null) game.offerDraw();
        });
        actions.addView(drawButton, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button resignButton = new Button(this);
        resignButton.setText("Resign");
        resignButton.setOnClickListener(v -> confirmResign());
        actions.addView(resignButton, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        rematchButton = new Button(this);
        rematchButton.setText("Rematch");
        rematchButton.setOnClickListener(v -> {
            if (game != null) game.offerRematch();
        });
        actions.addView(rematchButton, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button leaveButton = new Button(this);
        leaveButton.setText("Leave");
        leaveButton.setOnClickListener(v -> leaveGame());
        actions.addView(leaveButton, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        screen.addView(actions);

        movesScroll = new ScrollView(this);
        movesScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        movesText = new TextView(this);
        movesText.setTextSize(13f);
        movesText.setPadding(dp(12), dp(4), dp(12), dp(4));
        movesText.setTypeface(Typeface.MONOSPACE);
        movesScroll.addView(movesText);
        screen.addView(movesScroll);

        chatScroll = new ScrollView(this);
        chatText = new TextView(this);
        chatText.setTextSize(13f);
        chatText.setPadding(dp(12), dp(4), dp(12), dp(4));
        chatScroll.addView(chatText);
        screen.addView(chatScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(96)));

        LinearLayout chatBar = new LinearLayout(this);
        chatBar.setOrientation(LinearLayout.HORIZONTAL);
        chatBar.setPadding(dp(8), 0, dp(8), dp(8));
        chatInput = new EditText(this);
        chatInput.setHint("Message");
        chatInput.setMaxLines(2);
        chatBar.addView(chatInput, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button send = new Button(this);
        send.setText("Send");
        send.setOnClickListener(v -> {
            if (game != null) game.sendChat(chatInput.getText().toString());
            chatInput.setText("");
        });
        chatBar.addView(send);
        screen.addView(chatBar);
        return screen;
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                NOTIFICATION_PERMISSION_REQUEST);
    }

    // ─── screens ────────────────────────────────────────────────

    private void showLogin() {
        loginScreen.setVisibility(View.VISIBLE);
        contactsScreen.setVisibility(View.GONE);
        gameScreen.setVisibility(View.GONE);
        setTopStatus("Not signed in");
    }

    private void showContacts() {
        loginScreen.setVisibility(View.GONE);
        gameScreen.setVisibility(View.GONE);
        contactsScreen.setVisibility(View.VISIBLE);
        String name = app.selfDisplayName();
        if (app.isReady()) {
            setTopStatus("Signed in" + (name.isEmpty() ? "" : " as " + name));
        }
        if (contactsUi == null) return;
        ContactsService live = app.contacts();
        contactsUi.setContacts(live == null
                ? java.util.Collections.emptyList() : live.allContacts(""));
        contactsUi.onSessionState(sessionState(), "");
        switch (app.connection()) {
            case READY:
                contactsUi.setHint("");
                break;
            case CONNECTING:
                contactsUi.setHint("Connecting to Bale…");
                break;
            case FAILED:
                contactsUi.setHint(app.lastError().isEmpty()
                        ? "Not connected — tap Reconnect" : app.lastError());
                break;
            default:
                contactsUi.setHint("Not signed in");
                break;
        }
    }

    private void createGame(MatchSession ready) {
        if (ready == null) return;
        match = ready;
        PlayerColor color = ready.color();
        if (color == null) return; // colour is assigned by the host's welcome
        // A rematch keeps the call but swaps colours and starts a new game id,
        // so the presenter is rebuilt whenever the assigned colour changes.
        if (game != null && game.playerColor() == color) return;
        game = new GamePresenter(this, this, color, ready.remoteName());
        board.setTapListener(square -> {
            if (game != null) game.tap(square);
        });
        board.setOrientation(color);
        game.setChat(ready.chat().history());
        game.onConnection(ready.state());
        GameSnapshot snapshot = ready.snapshot();
        if (snapshot != null) game.onSnapshot(snapshot);
        loginScreen.setVisibility(View.GONE);
        contactsScreen.setVisibility(View.GONE);
        gameScreen.setVisibility(View.VISIBLE);
        setTopStatus("Game with " + (ready.remoteName().isEmpty() ? "opponent" : ready.remoteName()));
        ChessCallService.start(this);
    }

    private ChessSession.State sessionState() {
        ChessSession session = app.session();
        return session == null ? ChessSession.State.IDLE : session.state();
    }

    private void leaveGame() {
        ChessSession session = app.session();
        if (session != null && session.state() != ChessSession.State.IDLE) {
            session.hangUp();
        }
        match = null;
        game = null;
        ChessCallService.stop(this);
        showContacts();
    }

    // ─── auth actions ───────────────────────────────────────────

    private void startAuth() {
        String phone = phoneInput.getText().toString().trim();
        if (phone.isEmpty()) {
            loginStatus.setText("Enter your Bale phone number");
            return;
        }
        pendingPhone = phone;
        setLoginBusy(true, "Requesting an SMS code…");
        app.startPhoneAuth(phone).whenComplete((result, failure) -> runOnUiThread(() -> {
            setLoginBusy(false, "");
            if (failure != null || result == null) {
                loginStatus.setText("Could not send the code. Check the number and retry.");
                return;
            }
            pendingTransaction = result.transactionHash;
            signupPrompted = false;
            otpInput.setVisibility(View.VISIBLE);
            verifyButton.setVisibility(View.VISIBLE);
            otpInput.requestFocus();
            loginStatus.setText(result.registered
                    ? "Code sent. Enter the SMS code."
                    : "Code sent. New account — enter the SMS code, then pick a name.");
        }));
    }

    private void submitOtp() {
        if (pendingTransaction.isEmpty()) {
            loginStatus.setText("Request a code first");
            return;
        }
        String code = otpInput.getText().toString().trim();
        if (code.isEmpty()) {
            loginStatus.setText("Enter the SMS code");
            return;
        }
        setLoginBusy(true, "Verifying…");
        app.submitOtp(pendingTransaction, code).whenComplete((result, failure) ->
                runOnUiThread(() -> {
                    setLoginBusy(false, "");
                    if (failure != null || result == null) {
                        loginStatus.setText("Verification failed. Try again.");
                        return;
                    }
                    handleAuthResult(result);
                }));
    }

    private void submitName() {
        String name = nameInput.getText().toString().trim();
        if (name.isEmpty()) {
            loginStatus.setText("Pick a display name");
            return;
        }
        if (pendingTransaction.isEmpty()) {
            loginStatus.setText("Request a code first");
            return;
        }
        setLoginBusy(true, "Creating the account…");
        app.submitSignupName(pendingTransaction, name).whenComplete((result, failure) ->
                runOnUiThread(() -> {
                    setLoginBusy(false, "");
                    if (failure != null || result == null) {
                        loginStatus.setText("Could not create the account. Try again.");
                        return;
                    }
                    handleAuthResult(result);
                }));
    }

    private void handleAuthResult(AppContainer.AuthResult result) {
        if (result.authenticated) {
            loginStatus.setText("Signed in");
            showContacts();
            return;
        }
        if (result.needsSignup) {
            pendingTransaction = result.transactionHash == null
                    ? pendingTransaction : result.transactionHash;
            signupPrompted = true;
            nameInput.setVisibility(View.VISIBLE);
            createAccountButton.setVisibility(View.VISIBLE);
            nameInput.requestFocus();
            loginStatus.setText("New Bale account: choose a display name.");
            return;
        }
        loginStatus.setText(result.error == null || result.error.isEmpty()
                ? "Sign-in failed" : result.error);
    }

    private void setLoginBusy(boolean busy, String message) {
        requestCodeButton.setEnabled(!busy);
        verifyButton.setEnabled(!busy);
        createAccountButton.setEnabled(!busy);
        phoneInput.setEnabled(!busy);
        otpInput.setEnabled(!busy);
        nameInput.setEnabled(!busy);
        if (!message.isEmpty()) loginStatus.setText(message);
    }

    // ─── AppContainer.Listener (main thread) ────────────────────

    @Override
    public void onAuthChanged(boolean authenticated) {
        if (authenticated) {
            showContacts();
            app.refreshContacts();
        } else if (app.hasStoredToken()) {
            // Transient failure: stay on contacts with a Reconnect button.
            showContacts();
        } else {
            // Only leave the contacts screen when there is genuinely no stored
            // session left (onAuthExpired clears the token first).
            showLogin();
        }
    }

    @Override
    public void onConnectionState(Connection state, String detail) {
        boolean hasDetail = detail != null && !detail.isEmpty();
        if (hasDetail) setTopStatus(detail);
        if (reconnectButton != null) {
            reconnectButton.setVisibility(state == Connection.READY || state == Connection.CONNECTING
                    ? View.GONE : View.VISIBLE);
        }
        if (contactsUi != null) {
            switch (state) {
                case READY:
                    contactsUi.clearError();
                    contactsUi.setHint("");
                    break;
                case CONNECTING:
                    contactsUi.setHint("Connecting to Bale…");
                    break;
                case FAILED:
                    contactsUi.setHint(hasDetail ? detail : "Not connected — tap Reconnect");
                    break;
                default:
                    contactsUi.setHint("Not signed in");
                    break;
            }
        }
    }

    @Override
    public void onSessionState(ChessSession.State state, String reasonCode) {
        if (contactsUi != null) contactsUi.onSessionState(state, "");
        if (state == ChessSession.State.INVITING) {
            setTopStatus("Calling…");
        } else if (state == ChessSession.State.CONNECTING) {
            setTopStatus("Connecting the call…");
        } else if (state == ChessSession.State.RINGING_INCOMING) {
            setTopStatus("Incoming call");
        } else if (state == ChessSession.State.RECONNECTING) {
            setTopStatus("Reconnecting…");
            if (game != null) game.onConnection(MatchSession.State.RECONNECTING);
        } else if (state == ChessSession.State.ENDED) {
            ChessCallService.stop(this);
            if (game != null) game.onConnection(MatchSession.State.ENDED);
            String reason = reasonCode == null || reasonCode.isEmpty()
                    ? "Call ended" : "Call ended (" + reasonCode + ")";
            toast(reason);
            match = null;
            game = null;
            showContacts();
        } else if (state == ChessSession.State.IDLE) {
            ChessCallService.stop(this);
            showContacts();
        }
    }

    @Override
    public void onIncomingInvitation(IncomingInvitation invitation) {
        if (incomingDialog != null) incomingDialog.dismiss();
        String name = invitation.displayName().isEmpty() ? "A contact" : invitation.displayName();
        incomingDialog = new AlertDialog.Builder(this)
                .setTitle("Chess call")
                .setMessage(name + " is calling. Accept the Bale call to play chess?")
                .setCancelable(false)
                .setPositiveButton("Accept", (dialog, which) -> respondIncoming(true))
                .setNegativeButton("Decline", (dialog, which) -> respondIncoming(false))
                .show();
    }

    @Override
    public void onIncomingResolved(boolean accepted) {
        if (incomingDialog != null) {
            incomingDialog.dismiss();
            incomingDialog = null;
        }
    }

    @Override
    public void onMatchReady(MatchSession ready) {
        createGame(ready);
    }

    @Override
    public void onMatchState(MatchSession.State state) {
        if (game != null) game.onConnection(state);
        if (state == MatchSession.State.IN_GAME && match != null && game == null) {
            createGame(match);
        }
        if (state == MatchSession.State.ENDED) {
            ChessCallService.stop(this);
        }
    }

    @Override
    public void onSnapshot(GameSnapshot snapshot) {
        if (match == null && app.session() != null) match = app.session().match();
        if (match != null) createGame(match);
        if (game != null) game.onSnapshot(snapshot);
    }

    @Override
    public void onReject(String code, String message) {
        if (game != null) game.onReject(code, message);
    }

    @Override
    public void onDrawOffer() {
        if (game == null) return;
        game.onDrawOffer();
        new AlertDialog.Builder(this)
                .setTitle("Draw offered")
                .setMessage("Your opponent offers a draw.")
                .setPositiveButton("Accept", (dialog, which) -> game.confirmDraw(true))
                .setNegativeButton("Decline", (dialog, which) -> game.confirmDraw(false))
                .show();
    }

    @Override
    public void onDrawResponse(boolean accepted, String reason) {
        if (game != null) game.onDrawResponse(accepted, reason);
    }

    @Override
    public void onRematchOffer() {
        if (game == null) return;
        game.onRematchOffer();
        new AlertDialog.Builder(this)
                .setTitle("Rematch")
                .setMessage("Your opponent wants another game. Colours swap.")
                .setPositiveButton("Play", (dialog, which) -> game.confirmRematch(true))
                .setNegativeButton("No", (dialog, which) -> game.confirmRematch(false))
                .show();
    }

    @Override
    public void onRematchResponse(boolean accepted) {
        if (game != null) game.onRematchResponse(accepted);
    }

    @Override
    public void onChat(ChatMessage message) {
        if (game != null) game.onChat(message);
    }

    @Override
    public void onError(String code, String message) {
        String text = message == null || message.isEmpty() ? code : message;
        setTopStatus(text);
        if (contactsUi != null) contactsUi.onError(code, message);
    }

    @Override
    public void onMatchEnded(String reason) {
        ChessCallService.stop(this);
        toast(reason == null || reason.isEmpty() ? "Game over" : "Game over (" + reason + ")");
    }

    @Override
    public void onContactsChanged(List<InviteCandidate> invitable, List<Contact> all) {
        if (contactsUi != null) contactsUi.setContacts(all);
        if (swipe != null) swipe.setRefreshing(false);
    }

    @Override
    public void onContactsError(String code, String message) {
        if (contactsUi != null) contactsUi.onError(code, message);
        if (swipe != null) swipe.setRefreshing(false);
    }

    // ─── ContactsPresenter.View ─────────────────────────────────

    @Override
    public void renderRows(List<ContactsPresenter.Row> rows) {
        contactRows.removeAllViews();
        if (rows.isEmpty()) {
            TextView empty = new TextView(this);
            String text;
            if (contactsUi == null) {
                text = "No contacts loaded yet.";
            } else if (!contactsUi.query().trim().isEmpty()) {
                text = "No contacts match \"" + contactsUi.query().trim() + "\".";
            } else {
                text = contactsUi.statusLine();
            }
            empty.setText(text);
            empty.setPadding(dp(8), dp(16), dp(8), dp(8));
            contactRows.addView(empty);
            return;
        }
        for (ContactsPresenter.Row row : rows) {
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setPadding(0, dp(4), 0, dp(4));
            item.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout labels = new LinearLayout(this);
            labels.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(this);
            name.setText(row.displayName);
            name.setTextSize(16f);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            labels.addView(name);
            TextView detail = new TextView(this);
            detail.setText(row.detail);
            detail.setTextSize(12f);
            detail.setTextColor(0xFF607D8B);
            labels.addView(detail);
            item.addView(labels, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button action = new Button(this);
            action.setText(row.invitePending ? "Cancel" : "Invite");
            action.setEnabled(row.inviteEnabled || row.invitePending);
            action.setOnClickListener(v -> {
                if (contactsUi != null) contactsUi.invite(row);
            });
            item.addView(action);
            contactRows.addView(item);
        }
    }

    @Override
    public void renderStatus(String line, boolean busy, boolean canLoadMore, boolean inviting) {
        contactsStatus.setText(line);
        loadMoreButton.setEnabled(canLoadMore && !busy);
        if (swipe != null && swipe.isRefreshing() && !busy) swipe.setRefreshing(false);
    }

    @Override
    public void showError(String message) {
        toast(message);
    }

    // ─── ContactsPresenter.Actions ──────────────────────────────

    @Override
    public void refresh(Runnable done) {
        runInBackground(() -> {
            ContactsService live = app.contacts();
            if (live == null) {
                // Pull-to-refresh doubles as a reconnect when the session is
                // not ready yet.
                app.retryConnect();
            } else {
                live.refresh();
            }
            runOnUiThread(() -> {
                if (live != null && contactsUi != null) contactsUi.setContacts(live.allContacts(""));
                done.run();
            });
        });
    }

    @Override
    public void loadMore(Runnable done) {
        runInBackground(() -> {
            ContactsService live = app.contacts();
            if (live != null) live.loadMore();
            runOnUiThread(() -> {
                if (live != null) {
                    if (contactsUi != null) contactsUi.setContacts(live.allContacts(""));
                    if (live.isExhausted() && contactsUi != null) contactsUi.exhaust();
                }
                done.run();
            });
        });
    }

    @Override
    public void invite(String peerId) {
        ContactsService live = app.contacts();
        if (live == null) {
            toast("Contacts are still loading");
            return;
        }
        InviteCandidate candidate = null;
        for (InviteCandidate current : live.list("")) {
            if (current.peerId().equals(peerId)) {
                candidate = current;
                break;
            }
        }
        if (candidate == null) {
            toast("That contact cannot be invited");
            return;
        }
        app.invite(candidate).whenComplete((ignored, failure) -> {
            if (failure != null) {
                runOnUiThread(() -> toast(failure.getMessage() == null
                        ? "Could not place the call" : failure.getMessage()));
            }
        });
    }

    @Override
    public void cancelInvite() {
        ChessSession session = app.session();
        if (session != null) session.hangUp();
    }

    // ─── GamePresenter.Actions ──────────────────────────────────

    @Override
    public void move(String uci) {
        withMatch(m -> m.move(uci));
    }

    @Override
    public void resign() {
        withMatch(MatchSession::resign);
    }

    @Override
    public void offerDraw() {
        // GamePresenter sets its own "pending" flag before calling this, so we
        // only forward the intent; re-entering the presenter would loop.
        withMatch(MatchSession::offerDraw);
    }

    @Override
    public void respondDraw(boolean accept) {
        withMatch(m -> m.respondDraw(accept));
    }

    @Override
    public void offerRematch() {
        withMatch(MatchSession::offerRematch);
    }

    @Override
    public void respondRematch(boolean accept) {
        withMatch(m -> m.respondRematch(accept));
    }

    @Override
    public void sendChat(String text) {
        withMatch(m -> m.sendChat(text));
    }

    @Override
    public void requestSnapshot() {
        withMatch(MatchSession::requestSnapshot);
    }

    @Override
    public void leave() {
        ChessSession session = app.session();
        if (session != null) session.hangUp();
        match = null;
        game = null;
        ChessCallService.stop(this);
        showContacts();
    }

    private interface MatchAction {
        void run(MatchSession match);
    }

    private void withMatch(MatchAction action) {
        MatchSession current = match;
        if (current == null) {
            toast("The call is not ready yet");
            return;
        }
        try {
            action.run(current);
        } catch (RuntimeException failure) {
            toast(failure.getMessage() == null ? "Action failed" : failure.getMessage());
        }
    }

    private void confirmResign() {
        new AlertDialog.Builder(this)
                .setTitle("Resign")
                .setMessage("Resign this game?")
                .setPositiveButton("Resign", (dialog, which) -> {
                    if (game != null) game.resign();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ─── GamePresenter.View ─────────────────────────────────────

    @Override
    public void renderBoard(String fen, PlayerColor orientation, String lastMoveUci,
                            String selected, Set<String> targets) {
        board.setPosition(fen, orientation, lastMoveUci, selected, targets);
    }

    @Override
    public void renderStatus(String turnLine, String connectionLine, String banner) {
        gameStatus.setText(banner);
        connectionLabel.setText(connectionLine);
    }

    @Override
    public void renderMoves(List<String> sanTokens) {
        movesText.setText(join(sanTokens));
        movesScroll.post(() -> movesScroll.fullScroll(View.FOCUS_DOWN));
    }

    @Override
    public void renderChat(List<ChatMessage> messages) {
        StringBuilder out = new StringBuilder();
        for (ChatMessage message : messages) {
            out.append(message.outgoing() ? "You: " : "Them: ");
            out.append(message.text()).append('\n');
        }
        chatText.setText(out.toString());
    }

    @Override
    public void renderPromotionChoices(List<String> uciMoves) {
        if (uciMoves == null || uciMoves.isEmpty()) return;
        final List<String> choices = new ArrayList<>(uciMoves);
        String[] labels = new String[choices.size()];
        for (int i = 0; i < choices.size(); i++) {
            String uci = choices.get(i);
            char piece = uci.charAt(uci.length() - 1);
            labels[i] = pieceName(piece);
        }
        if (promotionDialog != null) promotionDialog.dismiss();
        promotionDialog = new AlertDialog.Builder(this)
                .setTitle("Promote to")
                .setItems(labels, (dialog, which) -> {
                    if (game != null) game.choosePromotion(choices.get(which));
                })
                .setNegativeButton("Cancel", (dialog, which) -> {
                    if (game != null) game.cancelPromotion();
                })
                .show();
    }

    @Override
    public void renderGameOver(String banner, boolean rematchOfferedByPeer, boolean rematchOfferedByMe) {
        gameStatus.setText(banner);
        rematchButton.setEnabled(!rematchOfferedByMe);
    }

    @Override
    public void scrollChatToEnd() {
        chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
    }

    // ─── helpers ────────────────────────────────────────────────

    private void respondIncoming(boolean accept) {
        ChessSession session = app.session();
        if (session == null) return;
        try {
            session.respondIncoming(accept);
        } catch (RuntimeException failure) {
            toast("No incoming call");
        }
        if (incomingDialog != null) {
            incomingDialog.dismiss();
            incomingDialog = null;
        }
    }

    private void runInBackground(Runnable work) {
        Thread thread = new Thread(work, "bale-chess-contacts");
        thread.setDaemon(true);
        thread.start();
    }

    private void setTopStatus(String text) {
        if (topStatus != null) topStatus.setText(text);
    }

    private void toast(String text) {
        if (text == null || text.isEmpty()) return;
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static String join(List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        for (String token : tokens) {
            if (out.length() > 0) out.append(' ');
            out.append(token);
        }
        return out.toString();
    }

    private static String pieceName(char piece) {
        switch (Character.toLowerCase(piece)) {
            case 'q': return "Queen";
            case 'r': return "Rook";
            case 'b': return "Bishop";
            case 'n': return "Knight";
            default: return String.valueOf(piece).toUpperCase(Locale.ROOT);
        }
    }
}

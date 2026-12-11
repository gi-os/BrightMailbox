package com.gios.brightmailbox.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gios.brightmailbox.data.Depth
import com.gios.brightmailbox.data.Msg
import com.gios.brightmailbox.data.Ration
import com.gios.brightmailbox.data.Reading
import com.gios.brightmailbox.data.Repo
import com.gios.brightmailbox.data.SenderRule
import com.gios.brightmailbox.mail.Outfile
import com.gios.brightmailbox.mail.Outgoing
import com.gios.brightmailbox.parcel.Parcels
import com.gios.brightmailbox.report.Detail
import com.gios.light.common.report.Trouble
import com.gios.brightmailbox.sort.Pile
import com.gios.brightmailbox.text.Clean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where the app is. Flat on purpose — LightOS supplies the back button. */
sealed interface Screen {
    data object Setup : Screen
    /**
     * Typing an app password for a service that uses one.
     *
     * [preset] names which provider was picked for the generic IMAP service — it decides
     * the servers, the title and the line telling you where to make the password. Null for
     * the two built-in services, which know all three already.
     */
    data class Password(
        val service: com.gios.brightmailbox.auth.Service,
        val preset: String? = null,
    ) : Screen
    /** The viewfinder, reading a sign-in code off the companion page. */
    data class Scan(val service: com.gios.brightmailbox.auth.Service) : Screen
    data object FirstSync : Screen
    data object Home : Screen
    data class Read(val key: String) : Screen
    data object Notices : Screen
    /**
     * Compose. [draftId] reopens one that was saved rather than starting a new message.
     *
     * Needed because a draft could otherwise be stranded: the compose screen restores "the
     * newest draft with no reply target", so writing two separate messages and leaving
     * both meant the older one was saved and never offered again, with nowhere to find it.
     */
    data class Write(
        val replyTo: Msg? = null,
        val draftId: Long = 0L,
        val mode: WriteMode = WriteMode.NEW,
        /**
         * Where CANCEL goes back to.
         *
         * It always went Home, which is wrong from the one screen where compose is
         * reached deliberately: opening a draft, deciding not to finish it, and being
         * thrown to the inbox loses the list you were working through. Home stays the
         * default because that is where WRITE is pressed from.
         */
        val from: Screen = Home,
    ) : Screen
    /** The list behind the hamburger: everything that is not reading today's mail. */
    data object Menu : Screen
    /** What is on its way, out of the mail — one row per tracking number. */
    data object Parcels : Screen
    /** One parcel, by `Parcels.Parcel.id`, and the carrier's own answer about it. */
    data class Parcel(val id: String) : Screen
    /** Mail that has been put away — archive is a place, not a deletion. */
    data object Archive : Screen
    /** Messages started and not sent. */
    data object Drafts : Screen
    /** Files saved out of attachments. */
    data object Downloads : Screen
    /** What you have written. Read off the server, never stored — see [Repo.sent]. */
    data object Sent : Screen
    /** Everything held by hand or flagged elsewhere, archived included. */
    data object Flagged : Screen
    /** One box, every pile, archived included. */
    data object Search : Screen
    data object Settings : Screen
    data object Rules : Screen
    /** One mailbox: rename it, or remove it. */
    data class AccountScreen(val id: String) : Screen
    /** Typing in the OAuth client id for a build that shipped without one. */
    data class ClientId(val service: com.gios.brightmailbox.auth.Service) : Screen
    /** Showing a sign-in code to enter on another device. */
    data class DeviceCode(val service: com.gios.brightmailbox.auth.Service) : Screen
}

/**
 * What the compose screen is for.
 *
 * Only the prefill differs — recipients, subject and whether the original is quoted — so
 * this is one screen with four openings rather than four screens. [FORWARD] is the odd one:
 * it is not a reply, so it carries no In-Reply-To and starts with nobody in the To field.
 */
enum class WriteMode { NEW, REPLY, REPLY_ALL, FORWARD }

data class SyncProgress(val done: Int, val total: Int, val letters: Int, val notices: Int)

/**
 * Something slow, happening now.
 *
 * [total] of zero means it cannot be counted — sending a message is one step however long
 * it takes — and the bar sweeps instead of filling. Anything that CAN be counted counts,
 * which on a bulk archive is the difference between "it is working" and "it is a third of
 * the way through two hundred messages".
 */
data class Work(val label: String, val done: Int = 0, val total: Int = 0)

/**
 * One conversation: every message of a thread that is currently on the list.
 *
 * Not every message of the thread — only the ones the list query returned, which is why a
 * count here means "new in this conversation" rather than how long the conversation is.
 * The reader's footer is the place that goes and finds the rest, archive included.
 *
 * Ordered newest first, because that is the message the row is about: its sender, its
 * subject and its time are what the row shows, and it is what opens on a tap.
 */
data class Conversation(val id: String, val messages: List<Msg>) {
    val newest: Msg get() = messages.first()
    val count: Int get() = messages.size

    /** Starred anywhere in the thread. A hold is about the conversation, not one reply. */
    val starred: Boolean get() = messages.any { it.starred }

    /**
     * Read means read to the end.
     *
     * Any unread message makes the whole conversation unread, so a reply that lands on a
     * thread you had finished brings it back rather than hiding behind the messages you
     * already got through.
     */
    val read: Boolean get() = messages.all { it.readHere }

    /** On screen because of something the user did, so the ration has no say over it. */
    val held: Boolean get() = starred || read

    /** The best message in it — a long exchange is not buried by a short opener. */
    val score: Double get() = messages.maxOf { it.score }
}

/**
 * How many messages to fetch the text of before anybody taps one.
 *
 * Was 8 letters and 2 notices, from when those were the only two screens. There are five
 * lists now — letters, notices in full, the archive, search results and a thread — so most
 * of what can be tapped was never covered, and every one of those opens paid a cold IMAP
 * round trip with nothing on screen. That is the "some letters open slow" report.
 *
 * Sequential on one pooled connection, so this is bounded work rather than a stampede,
 * and every failure is swallowed. Notices are fetched too, and generously: they are the
 * pile with hundreds of rows in it.
 */
private const val PREFETCH = 20
private const val PREFETCH_NOTICES = 12

class MailboxViewModel(app: Application) : AndroidViewModel(app) {

    val repo = Repo.get(app)
    private val notifier = com.gios.brightmailbox.notify.Notifier(app)

    private val _screen = MutableStateFlow<Screen>(
        if (repo.auth.isSignedIn) Screen.Home else Screen.Setup,
    )
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    private val _progress = MutableStateFlow<SyncProgress?>(null)
    val progress: StateFlow<SyncProgress?> = _progress.asStateFlow()

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /**
     * Specifically: a message is being sent.
     *
     * Separate from [busy], which means "the app is talking to a server" and is set by
     * every sync, every sign-in and every refresh. The compose screen read [busy] to label
     * its button, so a background sync — which happens on open and every fifteen minutes —
     * made it say SENDING while nothing was being sent, and disabled the button at the same
     * time, so the state was both wrong and sticky. A flag shared by three operations
     * cannot answer a question about one of them.
     */
    private val _sending = MutableStateFlow(false)
    val sending: StateFlow<Boolean> = _sending.asStateFlow()

    /**
     * The slow thing currently happening, drawn as a line across the top of the screen.
     *
     * One bar for the whole app rather than a spinner per screen: these operations
     * outlive the screen that started them — archiving two hundred notices continues
     * while you walk back to the inbox — so the report belongs above every screen, not
     * inside one.
     *
     * A bulk action gets ONE bar for the batch, never one per message.
     */
    private val _work = MutableStateFlow<Work?>(null)
    val work: StateFlow<Work?> = _work.asStateFlow()

    /**
     * Run something slow with the bar up, and take it down however it ends.
     *
     * `finally`, because a thrown exception is exactly the case where a bar left on screen
     * would be worst: the app would look permanently busy after the one operation that
     * actually failed.
     */
    private suspend fun <T> working(label: String, block: suspend ((Int, Int) -> Unit) -> T): T {
        _work.value = Work(label)
        return try {
            block { done, total -> _work.value = Work(label, done, total) }
        } finally {
            _work.value = null
        }
    }

    /**
     * Which day the Letters list is showing.
     *
     * A read letter stays on the list until the day turns, and the query is told which
     * day that is — so something has to re-ask. [refreshRation] moves this, and it runs
     * every time Home is entered, which is the moment that matters: a phone left on the
     * bedside table overnight shows yesterday's greyed letters until it is picked up,
     * and then does not.
     */
    private val _day = MutableStateFlow(repo.today())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val letters = _day
        .flatMapLatest { repo.letters(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val notices = repo.notices()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val noticeCount = repo.unreadNotices()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /**
     * How many notices there are, counted rather than measured.
     *
     * Every screen used `notices.value.size`, and that list is capped at 300 rows — so a
     * busy mailbox said "NOTICES 300" permanently, and clearing a hundred of them changed
     * nothing on screen. The list is a page of results; this is the number.
     */
    val noticeTotal = repo.noticeTotal()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)
    val waiting = repo.waitingLetters()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /*
     * "Clear skies." is a claim, and it was being made before anything had been read.
     *
     * Every list here is a `stateIn` with an empty initial value, so for the first frames
     * of a launch the app holds an empty inbox that nothing has looked at yet — and Home
     * drew the empty screen on it. A mailbox with four hundred messages in it opened on
     * "your inbox is empty" every single time, for as long as the first query took.
     *
     * Two things have to have happened before that sentence is true, and they are
     * different questions: the database has answered, and the first check of this launch
     * has finished. The first is the flicker; the second is the honest part — a phone that
     * has just been handed a new account has an empty database and mail on the way.
     *
     * The database answer is read from its own short-lived collection rather than from the
     * flows above, because **a StateFlow drops a value equal to the one it holds**: Room
     * answering "empty" to an initial value of empty emits nothing at all, so there is no
     * emission to wait for up there.
     */
    private val _stored = MutableStateFlow(false)
    private val _checked = MutableStateFlow(false)
    val settled: StateFlow<Boolean> = combine(_stored, _checked) { a, b -> a && b }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val rules: StateFlow<List<SenderRule>> = repo.rules()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _allowed = MutableStateFlow(5)
    val allowed: StateFlow<Int> = _allowed.asStateFlow()

    private val _readToday = MutableStateFlow(0)
    val readToday: StateFlow<Int> = _readToday.asStateFlow()

    private val _body = MutableStateFlow<Clean.Body?>(null)
    val body: StateFlow<Clean.Body?> = _body.asStateFlow()

    /**
     * True while the open message's text is on its way.
     *
     * Needed because `body == null` meant two things and the reader could not tell them
     * apart: "not here yet" and "could not be fetched". It printed the same nothing for
     * both, which on a black screen is indistinguishable from a broken app — and was the
     * black screen being reported.
     */
    private val _fetching = MutableStateFlow(false)
    val fetching: StateFlow<Boolean> = _fetching.asStateFlow()

    /**
     * The sender's HTML for the open message, or null once we know there is none.
     *
     * Two flows rather than one because they arrive at different times and the reader
     * wants whichever is ready: the flattened text is on disk from the prefetch and draws
     * immediately, the HTML is read straight after. Without that split, a formatted
     * message would show nothing at all until both were in hand.
     */
    private val _html = MutableStateFlow<String?>(null)
    val html: StateFlow<String?> = _html.asStateFlow()

    /** What is attached to the open message. Names and sizes only; no bytes. */
    /**
     * The rest of the conversation the open message belongs to, oldest first.
     *
     * Shown under the message rather than as a separate conversation view. A thread on a
     * five-a-day ration is not a stream to scroll, it is context for the letter you were
     * given — "this is the fourth time this person has written about this" — and the
     * cheapest way to say that is to list what came before, where you can tap one to read
     * it.
     */
    private val _thread = MutableStateFlow<List<Msg>>(emptyList())
    val thread: StateFlow<List<Msg>> = _thread.asStateFlow()

    /**
     * The invitation in the open message, when there is one to answer.
     *
     * Invitations go to Notices — nothing here can show you a week — but answering one is
     * a mail action, not a calendar action: it is an email with a `method=REPLY` part, and
     * this app is the only one on the phone that can send it.
     */
    private val _invite = MutableStateFlow<com.gios.brightmailbox.text.Ics.Invite?>(null)
    val invite: StateFlow<com.gios.brightmailbox.text.Ics.Invite?> = _invite.asStateFlow()

    private val _rsvpSent = MutableStateFlow<String?>(null)
    val rsvpSent: StateFlow<String?> = _rsvpSent.asStateFlow()

    private val _attachments =
        MutableStateFlow<List<com.gios.brightmailbox.mail.Attachment>>(emptyList())
    val attachments: StateFlow<List<com.gios.brightmailbox.mail.Attachment>> =
        _attachments.asStateFlow()

    /**
     * Which view the message on screen is in.
     *
     * Seeded from the setting and reset to it on every open, so the ··· sheet switches
     * *this* message rather than quietly changing the default. A per-message choice that
     * silently became permanent would be the worst of both.
     */
    private val _plainText = MutableStateFlow(repo.reading == Reading.PLAIN)
    val plainText: StateFlow<Boolean> = _plainText.asStateFlow()

    fun togglePlainText() { _plainText.value = !_plainText.value }

    /** From Settings. Applies to the next message opened, and to every one after. */
    fun setReading(r: Reading) {
        repo.reading = r
        _plainText.value = r == Reading.PLAIN
    }

    /**
     * Whether a Letter row shows a line of the message under it. Off by default.
     *
     * State as well as a preference, because the lists have to repaint the moment it is
     * switched — reading `repo.previews` straight from a row would give a value nothing
     * invalidates, and the setting would look like it had done nothing until the next
     * sync. Same reason [LocalAccountWords] is a composition local rather than a call.
     */
    private val _previews = MutableStateFlow(repo.previews)
    val previews: StateFlow<Boolean> = _previews.asStateFlow()

    fun setPreviews(on: Boolean) {
        repo.previews = on
        _previews.value = on
    }

    /**
     * The message being read, held here rather than looked up in the lists.
     *
     * The reader used to find its message by key in `letters + notices`, and opening a
     * Letter sets `readHere`, which is a column the Letters query filters on. So the row
     * left the list a second after it was opened, the lookup returned null, and the reader
     * was replaced by the home screen mid-read — "opening an email immediately exits the
     * email". The screen being read must not depend on a query whose whole job is to stop
     * listing what has been read.
     */
    private val _opened = MutableStateFlow<Msg?>(null)
    val opened: StateFlow<Msg?> = _opened.asStateFlow()

    /**
     * The screen the reader was opened from.
     *
     * A message can be reached from four places now — the two piles, the archive and a
     * search — and every one of them used to end at Home when you left the message. Going
     * back to a list you were not in, and losing the search you had just typed, is the
     * kind of thing that makes an app feel like it is not listening.
     */
    private var cameFrom: Screen = Screen.Home

    /**
     * When the app last checked without being asked.
     *
     * The launch sync runs from a `LaunchedEffect`, and anything that rebuilds the
     * composition — a configuration change, and **creating a WebView can cause one** —
     * runs it again. That is the other half of "it keeps saying nothing new": not a timer,
     * but the same one-shot firing repeatedly. A minute's grace makes a second launch sync
     * a no-op without touching the fifteen-minute background schedule or the refresh
     * button, neither of which goes through here.
     */
    private var lastAutoSync = 0L

    /**
     * Listen for mail while the screen is on.
     *
     * IMAP IDLE, held only for as long as MainActivity is started — the caller cancels
     * this the moment the app stops being looked at, and the connection goes with it. No
     * service, no notification, nothing running behind your back, and therefore no battery
     * question to answer: it costs what having the app open costs.
     *
     * The fifteen-minute poll underneath is untouched. This is a way to hear sooner, not
     * the only way to hear — a server without IDLE, a network that will not hold a
     * connection, and a phone with the app closed all still get their mail on the old
     * schedule.
     *
     * `syncNow` rather than the silent check: something arriving while you are looking at
     * the list is exactly when the app should say so.
     */
    /*
     * A suspend function, **not** a `viewModelScope.launch`.
     *
     * That distinction is the feature. Launched into the ViewModel's scope this would
     * return a Job the instant it was called, outlive the screen that started it, and hold
     * a connection open for as long as the process lived — the exact thing this design
     * avoids. Suspending means the caller's scope owns it, and `repeatOnLifecycle` cancels
     * that scope when the activity stops.
     */
    suspend fun watch() {
        if (!repo.auth.isSignedIn) return
        repo.watch { syncNow(announce = true) }
    }

    /** The launch check: silent, and at most once a minute however often it is asked. */
    fun syncOnOpen() {
        // Nothing to check, or checked a moment ago: either way this launch is as
        // informed as it is going to get, and the empty screen may speak.
        if (!repo.auth.isSignedIn || System.currentTimeMillis() - lastAutoSync < 60_000) {
            _checked.value = true
            return
        }
        syncNow(announce = false)
    }

    /**
     * The signed-in mailboxes, as state rather than as a call.
     *
     * `auth.accounts()` reads SharedPreferences and returns a fresh list, so a screen that
     * called it directly never noticed a rename — it had no reason to recompose. Every
     * screen that names an account reads this instead, and anything that changes an
     * account calls [refreshAccounts].
     */
    /**
     * Rows this process has already drawn.
     *
     * A row fades in the first time it is seen and never again, so the list cascades on
     * the first draw and when mail arrives, and does NOT re-run every time you come back
     * from reading something. It lives on the ViewModel rather than in the screen's
     * composition for exactly that reason: the screen is rebuilt on every navigation.
     */
    val drawn = mutableSetOf<String>()

    private val _accounts = MutableStateFlow(repo.auth.accounts())
    val accounts: StateFlow<List<com.gios.brightmailbox.auth.Account>> = _accounts.asStateFlow()

    fun refreshAccounts() { _accounts.value = repo.auth.accounts() }

    init {
        refreshRation()
        viewModelScope.launch {
            combine(repo.letters(repo.today()), repo.notices()) { l, n -> l.size + n.size }
                .first()
            _stored.value = true
        }
    }

    fun go(s: Screen) {
        // Leaving the code screen is what stops the wait on a sign-in code, not the
        // screen being redrawn: a rotation or a rebuilt activity must keep the same code.
        if (_screen.value is Screen.DeviceCode && s !is Screen.DeviceCode) cancelDeviceSignIn()
        _screen.value = s
        if (s is Screen.Home) refreshRation()
    }

    fun said(message: String?) { _toast.value = message }

    private fun refreshRation() = viewModelScope.launch {
        _day.value = repo.today()
        _allowed.value = repo.allowedToday()
        _readToday.value = repo.readToday()
    }

    /* -------------------------------------------------------------------- reading */

    /**
     * Today's visible Letters.
     *
     * Beyond the ration they are not deleted and not hidden in a folder — they are
     * tomorrow's, and the count of what waits is shown.
     */
    /**
     * Today's letters, as conversations.
     *
     * **The ration counts conversations, not messages, and it has to.** A back-and-forth
     * with one person over an afternoon is four rows in a flat list, so a single exchange
     * could spend the whole day's five — and the list this app exists to keep short was
     * the one most likely to be filled by the person you talk to most. One thread is one
     * thing to read, so it takes one of the five.
     *
     * Grouping by `threadId`, which has been computed on the way in since v2.0 and read by
     * nothing but the reader's footer. A message whose thread root is unknown stands alone
     * under its own key rather than joining an empty-string bucket with every other
     * orphan.
     */
    fun visibleLetters(all: List<Msg>): List<Conversation> {
        val threads = all
            .groupBy { it.threadId.ifBlank { it.key } }
            .map { (id, msgs) -> Conversation(id, msgs.sortedByDescending { it.receivedAt }) }

        if (repo.ration == Ration.UNLIMITED) {
            return threads.sortedByDescending { it.newest.receivedAt }
        }
        /*
         * Two kinds of row, and only one of them is rationed.
         *
         * `held` is everything already read today and everything starred: it is on the
         * screen because of something the user did, so the ration has no say over it.
         * Rationing it would be perverse — reading a letter would make another letter
         * disappear to keep the count at five.
         *
         * A conversation counts as held once every message in it has been read. One
         * unread reply puts the whole thread back in front of you, which is the only
         * reading of "held" that survives somebody answering you.
         *
         * `_allowed` is already 5 minus what has been read today, so the two halves add
         * back up to five and the list does not grow as the day goes on.
         */
        val (held, fresh) = threads.partition { it.held }
        /*
         * Score picks, time orders.
         *
         * [fresh] arrives newest first. The ration is meant to hand back the letters worth
         * reading rather than merely the most recent, so the model still chooses WHICH
         * ones — but the five it chooses are then put back in time order, because a list
         * of five sorted by an invisible number is a list that looks shuffled.
         *
         * A thread is scored by its best message: a long exchange should not be buried
         * because it opened with a one-line "thanks".
         *
         * A coarse bucket, not the raw double: scores drift by thousandths on every sync
         * and sorting on the exact value would reshuffle the day's five for no visible
         * reason.
         */
        val picked = fresh.sortedWith(
            compareByDescending<Conversation> { (it.score * 20).toInt() }
                .thenByDescending { it.newest.receivedAt },
        ).take(_allowed.value)

        return (held + picked).sortedByDescending { it.newest.receivedAt }
    }

    val dayDone: Boolean
        get() = repo.ration == Ration.FIVE && _allowed.value == 0

    /** The one override: hold the wheel to unlock a sixth. */
    fun unlockOneMore() {
        repo.extraToday = repo.extraToday + 1
        refreshRation()
    }

    /**
     * Open a Letter or a Notice.
     *
     * The body is usually on disk already — [Repo.prefetchBodies] fetches the ones on the
     * front screen as soon as a sync finishes — so this is normally instant. When it is
     * not, the screen is up first and the text arrives into it, rather than the tap doing
     * nothing for two seconds.
     */
    fun open(msg: Msg, from: Screen = Screen.Home) = viewModelScope.launch {
        cameFrom = from
        _body.value = null
        _html.value = null
        _attachments.value = emptyList()
        _thread.value = emptyList()
        _invite.value = null
        _rsvpSent.value = null
        _opened.value = msg
        // Back to the default. The ··· sheet switches the message you are reading, not
        // the setting — leaving the last message's choice in place would make a one-off
        // look permanent and a permanent choice look like it had stopped working.
        _plainText.value = repo.reading == Reading.PLAIN

        /*
         * Read the cache BEFORE navigating, so the reader knows what it is drawing.
         *
         * The reader picks its whole layout off `html` — a white sheet in a WebView when
         * there is HTML, the app's black page when there is not. Navigating first meant
         * that choice was made while the answer was still null, so the first letter of a
         * session slid up as a black page and then snapped into a white sheet when the
         * fetch landed a moment later. The slide happened; it just happened to the wrong
         * layout, which is indistinguishable from no slide at all.
         *
         * This is a disk read of a file the prefetch already wrote, so it costs well
         * under a frame. A message nobody has fetched yet still opens immediately and
         * still says "getting the text…" — that case is honest, and it is rare, because
         * the prefetch covers exactly the messages that are on screen to be tapped.
         */
        val (cachedText, cachedHtml) = repo.cached(msg)
        _body.value = cachedText
        _html.value = cachedHtml
        go(Screen.Read(msg.key))

        // Whatever the cache could not answer. Both are no-ops when it could: `original`
        // reads an empty cache file as a definite "there is none" rather than a round trip.
        _fetching.value = cachedText == null || cachedHtml == null
        if (cachedText == null) _body.value = repo.body(msg)
        if (cachedHtml == null) _html.value = repo.original(msg)
        _fetching.value = false
        // Cheap: the list is cached beside the body and needs no extra round trip once
        // the body has been fetched once.
        _thread.value = repo.thread(msg)
        // Only worth asking for a message the sorter already recognised as one.
        if (msg.rule == "calendar") _invite.value = repo.invite(msg)
        _attachments.value = if (msg.hasAttachments) repo.attachments(msg) else emptyList()
        /*
         * A message you wrote is not a message you read.
         *
         * `repo.open` stamps the ration day, marks \Seen on the server by INBOX UID, and
         * feeds the learner a vote that the sender was worth reading. All three are wrong
         * for sent mail, and the middle one would address a UID in the wrong folder — on
         * a server that reuses UIDs across folders, it would mark a stranger's message
         * read.
         */
        if (msg.pile != "SENT") {
            repo.open(msg)
            refreshRation()
        }
    }

    /**
     * Fetch an attachment and hand the file back so the screen can open it.
     *
     * Says something first, because this is the one action in the app that can take
     * several seconds over IMAP with nothing on screen to show for it.
     */
    fun openAttachment(
        msg: Msg,
        att: com.gios.brightmailbox.mail.Attachment,
        onReady: (java.io.File) -> Unit,
    ) = viewModelScope.launch {
        said("Getting ${att.name}…")
        val f = repo.attachmentFile(msg, att)
        // The failure itself was noted in Repo, with the exception; this is the sentence.
        if (f == null) said("Could not fetch that file.") else { said(null); onReady(f) }
    }

    /**
     * Keep a copy of an attachment in the phone's Downloads folder.
     *
     * The name it lands under is reported back rather than a bare "Saved", because the
     * file has been renamed to something a filesystem will accept and the user has to be
     * able to find it again.
     */
    fun saveAttachment(msg: Msg, att: com.gios.brightmailbox.mail.Attachment) =
        viewModelScope.launch {
            said("Saving ${att.name}…")
            val name = repo.saveToDownloads(msg, att)
            if (name == null) Trouble.record("save an attachment to Downloads", null)
            said(if (name == null) "Could not save that file." else "Saved to Downloads as $name.")
        }

    /**
     * Hold a message on the screen, or let it go. The long press on any row.
     *
     * Says which way it went, because the mark is small and a hold is easy to do by
     * accident — the sentence is how you find out you did it. The row updates itself from
     * the database; nothing here has to tell it.
     */
    fun star(msg: Msg) = viewModelScope.launch {
        val on = !msg.starred
        repo.star(msg, on)
        said(if (on) "Held." else "Let go.")
    }

    /** Leave the message, back to the list it was opened from. */
    fun leaveReader() = go(cameFrom)

    /** Accept, decline or maybe. Sends the reply the organizer's calendar reads. */
    fun rsvp(msg: Msg, answer: com.gios.brightmailbox.text.Ics.Answer) = viewModelScope.launch {
        val inv = _invite.value ?: return@launch
        said("Sending ${answer.word.lowercase()}…")
        val ok = repo.rsvp(msg, inv, answer)
        if (ok) {
            _rsvpSent.value = answer.word
            said("${answer.word}. The organizer has been told.")
        } else {
            // Noted in Repo.rsvp with the exception, when there was one.
            said("Could not send that reply.")
        }
    }

    fun archive(msg: Msg) = viewModelScope.launch {
        repo.archive(msg)
        go(cameFrom)
    }

    /**
     * Put an archived message back in the inbox.
     *
     * Harder than archiving, and the reason is UIDs. `providerId` is
     * `"$uidValidity-$uid"` **relative to INBOX**, and a message that has been moved out
     * of INBOX no longer has that UID — so there is nothing to address it by. The message
     * is found in the archive folder by its **RFC 5322 Message-ID**, which is the one
     * identifier that survives a move between folders.
     *
     * The local row is then **deleted**, not un-archived, and a sync is kicked off. Moving
     * it back gives it yet another new UID, so keeping the old row would leave a stale
     * `providerId` pointing at nothing, and the next sync would fetch the same message
     * again under a different key and show it twice. Deleting and re-fetching is the only
     * version of this that leaves the database honest.
     */
    fun unarchive(msg: Msg) = viewModelScope.launch {
        val ok = working("Moving back") { repo.unarchive(msg) }
        if (!ok) {
            // A refusal (no Message-ID, not found) is not a failure; an exception was
            // already noted in Repo.unarchive.
            said("Could not move that back.")
            return@launch
        }
        said("Back in your inbox.")
        // Silent: the sentence above is the reply to what was asked for, and a second one
        // saying "Nothing new." a moment later would contradict it.
        syncNow(announce = false)
    }

    /**
     * Archive without going anywhere. The swipe on a row.
     *
     * [archive] is the reader's version and ends by leaving the message, which is right
     * there and wrong here — a swipe on the Notices screen would throw you back to Home
     * after every row. Says so afterwards, because the row simply disappearing is
     * indistinguishable from the row having been deleted, and it has not been: archive is
     * a move to All Mail.
     */
    /* ------------------------------------------------------------------ gestures */

    private val _swipeLeft = MutableStateFlow(repo.swipeLeft)
    val swipeLeft: StateFlow<com.gios.brightmailbox.data.Swipe> = _swipeLeft.asStateFlow()

    private val _swipeRight = MutableStateFlow(repo.swipeRight)
    val swipeRight: StateFlow<com.gios.brightmailbox.data.Swipe> = _swipeRight.asStateFlow()

    fun setSwipe(left: Boolean, to: com.gios.brightmailbox.data.Swipe) {
        if (left) {
            repo.swipeLeft = to
            _swipeLeft.value = to
        } else {
            repo.swipeRight = to
            _swipeRight.value = to
        }
    }

    /**
     * Turn a chosen action into the word behind the row and the thing that happens.
     *
     * Here rather than in the row, because every one of these verbs already exists on the
     * ViewModel with its own sentence and its own navigation rules — the **Here** variants
     * are the ones that do the work without leaving the list, which is the whole
     * difference between a swipe and a button inside a message.
     */
    fun swipe(
        action: com.gios.brightmailbox.data.Swipe,
        msg: Msg,
    ): com.gios.brightmailbox.ui.SwipeSpec? = when (action) {
        com.gios.brightmailbox.data.Swipe.NOTHING -> null
        com.gios.brightmailbox.data.Swipe.ARCHIVE ->
            SwipeSpec("ARCHIVE") { archiveHere(msg) }
        // The word follows the message: on something already held, the swipe lets it go.
        com.gios.brightmailbox.data.Swipe.HOLD ->
            SwipeSpec(if (msg.starred) "LET GO" else "HOLD") { star(msg) }
        com.gios.brightmailbox.data.Swipe.READ ->
            SwipeSpec("READ") { markRead(msg) }
        com.gios.brightmailbox.data.Swipe.DELETE ->
            SwipeSpec("DELETE") { deleteHere(msg) }
        com.gios.brightmailbox.data.Swipe.JUNK ->
            SwipeSpec("JUNK") { junkHere(msg) }
    }

    /**
     * The same swipe, on a whole conversation.
     *
     * A gesture on a collapsed thread has to act on the thing the row represents. Pushing
     * a row away and having three of its four messages stay behind — invisibly, since the
     * row was the only thing on screen — would be the worst kind of wrong: it would look
     * like it worked.
     *
     * A single-message conversation goes down the original path, so the ordinary case
     * keeps its ordinary behavior: no progress bar and nothing announced for archiving one
     * letter.
     */
    fun swipe(
        action: com.gios.brightmailbox.data.Swipe,
        c: Conversation,
    ): com.gios.brightmailbox.ui.SwipeSpec? {
        if (c.count == 1) return swipe(action, c.newest)
        return when (action) {
            com.gios.brightmailbox.data.Swipe.NOTHING -> null
            com.gios.brightmailbox.data.Swipe.ARCHIVE ->
                SwipeSpec("ARCHIVE") { archiveThese(c.messages) }
            com.gios.brightmailbox.data.Swipe.HOLD ->
                SwipeSpec(if (c.starred) "LET GO" else "HOLD") { holdThread(c) }
            com.gios.brightmailbox.data.Swipe.READ ->
                SwipeSpec("READ") { viewModelScope.launch { c.messages.forEach { repo.markRead(it) } } }
            com.gios.brightmailbox.data.Swipe.DELETE ->
                SwipeSpec("DELETE") { viewModelScope.launch { c.messages.forEach { repo.delete(it) } } }
            com.gios.brightmailbox.data.Swipe.JUNK ->
                SwipeSpec("JUNK") { viewModelScope.launch { c.messages.forEach { repo.junk(it) } } }
        }
    }

    /**
     * Open a conversation: the newest message, and the rest go quietly read.
     *
     * One thread is one of the day's five, so only the message actually put on screen is
     * charged to the ration — see [Repo.readRest]. Without that, opening a four-message
     * exchange would close the day.
     */
    fun openConversation(c: Conversation, from: Screen = Screen.Home) {
        open(c.newest, from)
        if (c.count > 1) viewModelScope.launch { repo.readRest(c.messages.drop(1)) }
    }

    /**
     * Hold or release a whole conversation, every message to the same state.
     *
     * Set, not toggled. Toggling each message independently on a thread where only one is
     * starred would star the other three and unstar that one, which from the outside looks
     * like the button did nothing.
     */
    fun holdThread(c: Conversation) = viewModelScope.launch {
        val on = !c.starred
        c.messages.forEach { repo.star(it, on) }
    }

    fun markRead(msg: Msg) = viewModelScope.launch {
        repo.markRead(msg)
        refreshRation()
    }

    /*
     * The list versions of the two destructive verbs.
     *
     * [delete] and [junk] leave the reader first, because the message they are working on
     * is the one on screen. Called from a row that is already in a list, that same call
     * would navigate you somewhere you did not ask to go — the identical split that
     * `archiveHere` exists for, and the bug it was written to fix.
     */
    fun deleteHere(msg: Msg) = viewModelScope.launch {
        val ok = working("Deleting") { repo.delete(msg) }
        said(if (ok) "Moved to Trash." else "Could not delete that — no Trash folder?")
    }

    fun junkHere(msg: Msg) = viewModelScope.launch {
        val ok = working("Reporting") { repo.junk(msg) }
        said(if (ok) "Moved to Junk." else "Could not report that — no Junk folder?")
    }

    fun archiveHere(msg: Msg) = viewModelScope.launch {
        repo.archive(msg)
        said("Archived.")
    }

    /**
     * Clear the Notices pile.
     *
     * Says how many, because a screen that empties with no word looks like a crash — and
     * because the number is the only confirmation there is. Archive, not delete: every
     * one of them is still in the mailbox.
     */
    /**
     * Archive everything on screen. The ALL button on Letters.
     *
     * Says the number afterwards, because the screen emptying is the same thing you would
     * see if the app had lost the mail — and archive is a move to All Mail, so the count
     * is also the reassurance that it is all still there.
     */
    fun archiveThese(rows: List<Msg>) = viewModelScope.launch {
        val n = working("Archiving") { p -> repo.archiveMany(rows, p) }
        said(if (n == 0) "Nothing to archive." else "$n archived.")
    }

    /**
     * Which page of the archive is on screen, and the page itself.
     *
     * Paged rather than capped at 500. A cap is invisible: message 501 is simply not
     * there, which looks exactly like mail that has gone missing. A page says which
     * hundred of how many you are looking at, and has somewhere to go next.
     */
    private val _archivePage = MutableStateFlow(0)
    val archivePage: StateFlow<Int> = _archivePage.asStateFlow()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val archived = _archivePage
        .flatMapLatest { repo.archived(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val archivedTotal = repo.archivedTotal()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val archivePageSize: Int get() = com.gios.brightmailbox.data.Repo.ARCHIVE_PAGE

    fun archiveGo(page: Int) {
        _archivePage.value = page.coerceAtLeast(0)
    }

    /**
     * Mail you have sent.
     *
     * A plain list rather than a Flow off the database, because it is not in the database
     * — it is a folder on the server that this app reads and forgets. Empty until the
     * screen asks, and re-asked every time the screen opens, so it is never stale.
     */
    private val _sent = MutableStateFlow<List<Msg>>(emptyList())
    val sent: StateFlow<List<Msg>> = _sent.asStateFlow()
    private val _sentLoading = MutableStateFlow(false)
    val sentLoading: StateFlow<Boolean> = _sentLoading.asStateFlow()
    /** False once a page comes back short, which is the end of the folder. */
    private val _sentMore = MutableStateFlow(true)
    val sentMore: StateFlow<Boolean> = _sentMore.asStateFlow()

    /**
     * The first page, and only if there is not one already.
     *
     * The screen used to reload on every entry, which meant **opening a sent message and
     * pressing back paid the whole fetch again** — twenty seconds of nothing, which reads
     * as the app having hung or lost your place. The list is kept; REFRESH is how you ask
     * for it again, and that is a button somebody presses on purpose.
     */
    fun loadSent(force: Boolean = false) = viewModelScope.launch {
        if (_sentLoading.value) return@launch
        if (!force && _sent.value.isNotEmpty()) return@launch
        _sentLoading.value = true
        val page = runCatching { repo.sent() }.getOrDefault(emptyList())
        _sent.value = page.distinctBy { it.key }
        _sentMore.value = page.size >= com.gios.brightmailbox.data.Repo.SENT_PAGE
        _sentLoading.value = false
    }

    /**
     * The next twenty, when the list has been scrolled to its end.
     *
     * Offset by what is already held rather than by a page number: with two mailboxes the
     * merged list is not a clean multiple of the page size, and counting rows is the only
     * number that means the same thing to both sides.
     */
    fun loadMoreSent() = viewModelScope.launch {
        if (_sentLoading.value || !_sentMore.value) return@launch
        _sentLoading.value = true
        val more = runCatching { repo.sent(offset = _sent.value.size) }.getOrDefault(emptyList())
        if (more.isEmpty()) {
            _sentMore.value = false
        } else {
            // Distinct again at the join: two pages can overlap if something was sent
            // between the two fetches, and a duplicate key is a crash in a LazyColumn.
            _sent.value = (_sent.value + more).distinctBy { it.key }
            _sentMore.value = more.size >= com.gios.brightmailbox.data.Repo.SENT_PAGE
        }
        _sentLoading.value = false
    }

    private val _results = MutableStateFlow<List<Msg>>(emptyList())
    val results: StateFlow<List<Msg>> = _results.asStateFlow()

    /** Search every pile. Debouncing is the screen's job; this just answers. */
    fun search(q: String) = viewModelScope.launch { _results.value = repo.search(q) }

    /**
     * Ask the server for mail this app never downloaded, then search again.
     *
     * Two steps on purpose: the fetch stores whatever it finds, and the local search then
     * picks it up along with everything already here — so one list, in one order, rather
     * than local results with a separate pile of remote ones underneath them.
     */
    fun searchFurther(q: String) = viewModelScope.launch {
        val n = working("Searching the server") { repo.searchServer(q) }
        _results.value = repo.search(q)
        said(
            when (n) {
                0 -> "Nothing further back."
                1 -> "1 more found."
                else -> "$n more found."
            },
        )
    }

    /**
     * Read the whole inbox again and reconcile everything held.
     *
     * Never touches the archive — see [Repo.deepSync]. Reported as a count rather than a
     * percentage because the total is unknown until it ends: the app is walking back
     * through a mailbox whose size it does not know.
     */
    fun deepRefresh() = viewModelScope.launch {
        if (_busy.value) return@launch
        _busy.value = true
        val added = working("Deep refresh") { p ->
            repo.deepSync { seen -> p(seen, 0) }
        }
        _busy.value = false
        refreshRation()
        said(
            when (added) {
                0 -> "Nothing new. Everything is up to date."
                1 -> "1 message added."
                else -> "$added messages added."
            },
        )
    }

    /**
     * Throw a message away.
     *
     * Leaves the reader first, then moves it — the message on screen is about to stop
     * existing, and a reader that keeps drawing it while the row underneath is deleted is
     * a screen showing something that is not there. Same ordering as ARCHIVE ALL, and for
     * the same reason.
     *
     * The confirmation is the screen's job, not this one's: this is the verb, and by the
     * time it is called the answer is yes.
     */
    fun delete(msg: Msg) = viewModelScope.launch {
        leaveReader()
        val ok = working("Deleting") { repo.delete(msg) }
        said(if (ok) "Moved to Trash." else "Could not delete that — no Trash folder?")
    }

    /** Report as junk: a move to the Junk folder plus a local rule. See [Repo.junk]. */
    fun junk(msg: Msg) = viewModelScope.launch {
        leaveReader()
        val ok = working("Reporting") { repo.junk(msg) }
        said(
            if (ok) "Moved to Junk. Mail from ${msg.senderName.ifBlank { msg.sender }} " +
                "will go to Notices."
            else "Could not report that — no Junk folder?",
        )
    }

    /**
     * Leave a mailing list.
     *
     * The page case is handed back rather than opened here — a ViewModel has no business
     * starting an activity, and the screen already owns the one browser intent in this
     * app. Everything else finishes without leaving.
     *
     * Archives the message afterwards on success. Unsubscribing from something and then
     * leaving it sitting in the pile is half a decision.
     */
    fun unsubscribe(msg: Msg, openPage: (String) -> Unit) = viewModelScope.launch {
        when (val out = working("Unsubscribing") { repo.unsubscribe(msg) }) {
            is Repo.Left.Done -> {
                repo.archive(msg)
                leaveReader()
                said("Unsubscribed. It may take a few days to take effect.")
            }
            is Repo.Left.Page -> {
                said("Opening their page…")
                openPage(out.url)
            }
            is Repo.Left.None -> said("This sender offers no way to unsubscribe.")
            is Repo.Left.Failed -> {
                Trouble.record("unsubscribe", Detail.ofText(out.why))
                said("Could not unsubscribe — ${out.why}.")
            }
        }
    }

    /**
     * Addresses this mailbox has dealt with, newest first.
     *
     * `recentCorrespondents()` has been in the DAO since v1 with **no callers at all** —
     * the table was written on every send and never once read back. Loaded as a plain list
     * and filtered in the composition rather than queried per keystroke: it is a few
     * hundred strings, and a database round trip per letter typed on a phone keyboard is
     * how a text field starts to stutter.
     */
    private val _addressBook = MutableStateFlow<List<String>>(emptyList())
    val addressBook: StateFlow<List<String>> = _addressBook.asStateFlow()

    fun loadAddressBook() = viewModelScope.launch {
        if (_addressBook.value.isEmpty()) _addressBook.value = repo.addressBook()
    }

    /**
     * Everything held, and how much of it there is.
     *
     * Two flows over one table rather than `list.size`, for the same reason the notice
     * count is its own query: a list that is capped reports its cap, and this one is not
     * capped but will be the moment somebody holds two hundred messages.
     */
    val flagged = repo.flagged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val flaggedCount = repo.flaggedCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** How many messages are waiting to go out. Zero almost always. */
    val queued = repo.queuedCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** How many gave up after five tries and are waiting for a person. */
    val failedSends = repo.failedCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /**
     * What is on its way, out of the table.
     *
     * A Flow rather than a scan: the list is stored now, so this is whatever is on disk and
     * it updates itself when a sync brings mail that advances a parcel. Nothing has to ask
     * for it, which is the point — opening the screen used to mean re-reading every body in
     * the mailbox to rebuild an answer that was almost always the same one.
     */
    val parcels = repo.parcels()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * The parcel list, asked for by hand.
     *
     * Goes to the server first, because the mail it is looking for is exactly the mail that
     * is not here: filed in the archive from another device, or arrived before its text was
     * ever cached. It runs through [working], so the bar at the bottom says so. Nothing is
     * returned — the table is written and the Flow does the rest.
     */
    fun sweepParcels() = viewModelScope.launch {
        working("Looking further back") { p -> repo.sweepParcels(p) }
    }

    /**
     * Put a parcel away.
     *
     * The other half of storing one. A recomputed row vanished on its own once the mail
     * stopped describing it; a stored row stays until somebody says otherwise — which is
     * the whole point, and also why this has to exist.
     */
    fun dismissParcel(p: Parcels.Parcel) = viewModelScope.launch {
        repo.dismissParcel(p.id)
        said("Put away.")
    }

    /** Once per session, so an empty list gets asked about without asking every time. */
    private var swept = false

    /**
     * The first empty look at the parcel list of a session goes to the server.
     *
     * "Nothing is coming" and "the mail that says otherwise is somewhere else" look exactly
     * alike on screen, and the empty list is where the difference matters. Only the first,
     * because a screen that searches the server every time it opens makes the phone worse.
     */
    fun sweepOnce() {
        if (swept) return
        swept = true
        sweepParcels()
    }

    /** How full the mailbox is, or null when the server does not publish a quota. */
    suspend fun storage(): com.gios.brightmailbox.mail.Quota? = repo.quota()

    fun downloads(): List<Triple<String, String, String>> = repo.downloads()

    /** ARCHIVE ALL from the menu: the whole inbox, both piles, minus what is held. */
    fun archiveInbox() = viewModelScope.launch {
        go(Screen.Home)
        val n = working("Archiving") { p -> repo.archiveInbox(p) }
        said(if (n == 0) "Nothing to archive." else "$n archived.")
    }

    fun archiveAllNotices() = viewModelScope.launch {
        /*
         * Leave first, archive second.
         *
         * It already ended on Home — but only after `repo.archiveAllNotices()` returned,
         * and that walks every notice and asks the server to MOVE it. On a pile of two
         * hundred that is a long silence with the screen unchanged, which reads as a
         * button that did nothing rather than one still working. The rows are removed
         * locally first inside the repository and the lists are reactive, so Home is
         * already correct by the time it draws.
         */
        go(Screen.Home)
        val n = working("Archiving") { p -> repo.archiveAllNotices(p) }
        said(if (n == 0) "Nothing to clear." else "$n archived.")
    }

    fun markAllNoticesRead() = viewModelScope.launch {
        repo.markAllNoticesRead()
        said("Marked read.")
    }

    fun move(msg: Msg, to: Pile) = viewModelScope.launch {
        said(repo.move(msg, to))
        go(Screen.Home)
    }

    fun dropRule(address: String) = viewModelScope.launch { repo.dropRule(address) }

    /* -------------------------------------------------------------------- sign-in */

    /**
     * Finish the OAuth round trip.
     *
     * Runs on the ViewModel's scope rather than the activity's, because the first sync it
     * triggers walks a whole mailbox and must not die if the activity is recreated when
     * the browser hands control back.
     */
    /**
     * Sign in with an app password.
     *
     * The credential is checked against the IMAP server before it is stored, so the
     * failure the user sees is "that is not an app password" at the moment they typed
     * it — not a sync that silently never runs. [onDone] carries the error sentence, or
     * null when the account was added and the first sync has started.
     */
    fun signInWithPassword(
        service: com.gios.brightmailbox.auth.Service,
        email: String,
        password: String,
        servers: com.gios.brightmailbox.auth.Servers? = null,
        provider: String = "",
        onDone: (String?) -> Unit,
    ) = viewModelScope.launch {
        _busy.value = true
        val result = repo.auth.signInWithPassword(service, email, password, servers, provider)
        _busy.value = false
        result.fold(
            onSuccess = { onDone(null); refreshAccounts(); firstSync() },
            onFailure = {
                Trouble.record("sign in", Detail.of(it))
                onDone(it.message ?: "That did not work.")
            },
        )
    }

    /**
     * Sign in from the companion page's QR.
     *
     * Errors go to [said] rather than the screen's inline error, because a scan can be
     * started from anywhere and the toast is the one surface that is always visible.
     */
    fun signInFromQr(text: String) = viewModelScope.launch {
        when (val p = com.gios.brightmailbox.auth.QrSignIn.parse(text)) {
            is com.gios.brightmailbox.auth.QrSignIn.Result.Bad -> said(p.why)
            is com.gios.brightmailbox.auth.QrSignIn.Result.Ok -> {
                _busy.value = true
                val r = repo.auth.signInWithPassword(p.service, p.email, p.password)
                _busy.value = false
                r.fold(
                    onSuccess = { refreshAccounts(); firstSync() },
                    onFailure = {
                        Trouble.record("sign in from a code", Detail.of(it))
                        said(it.message ?: "That code did not work.")
                    },
                )
            }
        }
    }

    /**
     * Sign in with a code entered on another device.
     *
     * One job at a time: asking for a new code, or going to another screen, cancels the
     * wait on the old one. Redrawing the same screen does not. The screen reads [deviceGrant] and [deviceError]; both null means
     * the code has been asked for and not answered yet.
     */
    private val _deviceGrant = MutableStateFlow<com.gios.brightmailbox.auth.DeviceCode.Grant?>(null)
    val deviceGrant: StateFlow<com.gios.brightmailbox.auth.DeviceCode.Grant?> = _deviceGrant.asStateFlow()
    private val _deviceError = MutableStateFlow<String?>(null)
    val deviceError: StateFlow<String?> = _deviceError.asStateFlow()
    private var deviceJob: kotlinx.coroutines.Job? = null

    fun startDeviceSignIn(service: com.gios.brightmailbox.auth.Service, fresh: Boolean = false) {
        // The screen asks every time it is drawn. A code already being waited on stays:
        // the user may have typed it on the other device a second ago.
        if (!fresh && deviceJob?.isActive == true) return
        deviceJob?.cancel()
        _deviceGrant.value = null
        _deviceError.value = null
        deviceJob = viewModelScope.launch {
            val grant = repo.auth.beginDeviceCode(service).getOrElse {
                Trouble.record("get a sign-in code", Detail.of(it))
                _deviceError.value = it.message ?: "Could not get a code."
                return@launch
            }
            _deviceGrant.value = grant
            repo.auth.finishDeviceCode(service, grant).fold(
                onSuccess = {
                    _deviceGrant.value = null
                    refreshAccounts()
                    firstSync()
                },
                onFailure = {
                    Trouble.record("sign in with a code", Detail.of(it))
                    _deviceGrant.value = null
                    _deviceError.value = it.message ?: "Sign-in didn't complete."
                },
            )
        }
    }

    fun cancelDeviceSignIn() {
        deviceJob?.cancel()
        deviceJob = null
        _deviceGrant.value = null
        _deviceError.value = null
    }

    fun completeSignIn(uri: android.net.Uri) = viewModelScope.launch {
        val account = try {
            repo.auth.onRedirect(uri)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Trouble.record("finish signing in", Detail.of(e))
            null
        }
        if (account == null) {
            // Deduped against the one above: the first reason of a cascade is the one kept.
            Trouble.record("finish signing in", null)
            said("Sign-in didn't complete.")
            return@launch
        }
        refreshAccounts()
        firstSync().join()
    }

    /* -------------------------------------------------------------------- syncing */

    fun firstSync() = viewModelScope.launch {
        go(Screen.FirstSync)
        _progress.value = SyncProgress(0, 0, 0, 0)
        runCatching {
            repo.firstSync { done, total, letters, notices ->
                _progress.value = SyncProgress(done, total, letters, notices)
            }
        }.onFailure {
            if (it !is kotlinx.coroutines.CancellationException) {
                Trouble.record("finish the first sync", Detail.of(it))
            }
            said("Sync failed. It will keep trying in the background.")
        }
        refreshRation()
        prefetch()
    }

    /**
     * Check now, and say what happened.
     *
     * Both outcomes are reported. A refresh that finds nothing says so, because the
     * complaint that prompted this was "it isn't populating even after refreshing" — and
     * a button that looks identical whether it worked, found nothing, or failed to
     * connect is a button you press again rather than a fact you can act on.
     */
    /**
     * @param announce whether to say what happened. **A sentence is a reply to something
     *   the user did**, and the automatic checks — on launch, and after putting a message
     *   back in the inbox — are not that. "Nothing new." appearing on its own while you
     *   are reading is the app talking to itself, and that is what was being reported.
     *   A failure is always announced: silence is the thing that made a broken sync
     *   invisible in the first place.
     */
    fun syncNow(announce: Boolean = true) = viewModelScope.launch {
        if (_busy.value) return@launch
        _busy.value = true
        lastAutoSync = System.currentTimeMillis()
        runCatching { repo.sync(limit = 30) }
            .onSuccess { r ->
                /*
                 * Notify from HERE too, not only from the background worker.
                 *
                 * `Notifier.letters` had exactly one caller — `SyncWorker` — so pressing
                 * refresh and finding mail made no sound at all. The sound is not a
                 * property of *who asked* for the sync, it is a property of mail having
                 * arrived, and it belongs on every path that can discover that.
                 */
                if (r.newLetters > 0) {
                    notifier.letters(
                        r.newLetters,
                        r.firstLetter?.senderName,
                        r.firstLetter?.subject,
                        repo.chime,
                        repo.customSound,
                    )
                }
                when {
                    // The chip for this was raised in Repo.sync, with the exception.
                    r.failures.isNotEmpty() -> said(r.failures.first())
                    !announce -> Unit
                    r.fetched > 0 -> said("${r.fetched} new.")
                    else -> said("Nothing new.")
                }
            }
            .onFailure {
                if (it !is kotlinx.coroutines.CancellationException) {
                    Trouble.record("check mail", Detail.of(it))
                }
                said("Couldn't reach the server.")
            }
        _busy.value = false
        // However it went, the first check of this launch is over and the empty screen
        // has an answer to report — including "couldn't reach the server", which it shows
        // instead of claiming the inbox is empty.
        _checked.value = true
        refreshRation()
        prefetch()
    }

    /**
     * Fetch the text of the Letters on the front screen, quietly, after a sync.
     *
     * IMAP carries no snippet, so an unfetched message has nothing to show while its body
     * is on its way — the reader opens on an empty page for as long as the round trip
     * takes. The ration means the number of Letters that can be opened today is small and
     * known, so fetching exactly those costs one short burst on a connection that is
     * already open and makes every open instant.
     */
    private fun prefetch() = viewModelScope.launch {
        runCatching {
            repo.prefetchBodies(
                letters.value.take(PREFETCH),
                notices.value.take(PREFETCH_NOTICES),
            )
        }
    }

    /* -------------------------------------------------------------------- writing */

    val drafts = repo.drafts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * One draft write at a time.
     *
     * The compose screen saves while you type and again as it leaves, and a send drops or
     * queues the same row. Two of those in flight together with the row not yet
     * numbered is how a draft becomes two drafts: both insert with id 0. Serializing
     * them, and reading the screen's state *inside* the lock, means the second write
     * always sees the id the first one was given.
     */
    private val draftLock = Mutex()

    /**
     * Keep what is on the compose screen.
     *
     * Fire-and-forget on the ViewModel's scope, not the screen's: this is called as the
     * screen is going away, and a coroutine tied to the composition would be cancelled
     * halfway through the write that is meant to save it.
     *
     * @param snapshot read under [draftLock], so it sees the id an earlier save assigned.
     *   Returning null means "nothing to keep after all" — the message was sent in the
     *   meantime, or nothing was ever touched.
     * @param files the attachments, or null when they have not changed since last time.
     */
    fun keepDraft(
        snapshot: () -> com.gios.brightmailbox.data.Draft?,
        files: () -> List<Outfile>? = { null },
        onSaved: (Long) -> Unit = {},
    ) = viewModelScope.launch {
        draftLock.withLock {
            val d = snapshot() ?: return@withLock
            onSaved(repo.keepDraft(d, files()))
        }
    }

    fun dropDraft(id: Long) = viewModelScope.launch { draftLock.withLock { repo.dropDraft(id) } }

    /** Reopening a draft: its files, back off disk. */
    suspend fun draftFiles(d: com.gios.brightmailbox.data.Draft): List<Outfile> = repo.draftFiles(d)

    fun send(
        accountId: String,
        msg: Outgoing,
        /** Read late, under the lock: an autosave may number the draft while SMTP runs. */
        draftId: () -> Long = { 0L },
        /** Called when it did not go, so the screen can start keeping the draft again. */
        onFailed: () -> Unit = {},
        /** Called with the row it was queued under, so the screen keeps editing that one. */
        onQueued: (Long) -> Unit = {},
    ) = viewModelScope.launch {
        _sending.value = true
        _work.value = Work("Sending")
        val failed: Exception? = try {
            repo.send(accountId, msg)
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }
        if (failed == null) {
            // Only once it is gone. "Not sent. Your draft is still here." has to be
            // true, and it was not: nothing was keeping the draft at all.
            draftLock.withLock { repo.dropDraft(draftId()) }
            said("Sent.")
            go(Screen.Home)
        } else {
            /*
             * Queue it rather than hand it back.
             *
             * "Your draft is still here" was true and still asked the person to be the
             * retry loop: press send, walk into a tunnel, remember later. A queued
             * message goes out on the next sync, which is on open and every fifteen
             * minutes — so send means will send.
             *
             * `onFailed()` still runs: the compose screen has to start keeping its
             * draft again, because the row it is about to be saved into is the very
             * one that is now queued.
             *
             * The files go into the queue with it. They used to be dropped, and the
             * sentence said so; now they are written beside the row and the retry sends
             * them. See [com.gios.brightmailbox.data.Draft.files].
             */
            onFailed()
            Trouble.record("send a message", Detail.of(failed))
            val why = failed.message?.replace('\n', ' ')?.take(160)
                ?: failed::class.java.simpleName
            val id = draftLock.withLock {
                repo.queue(
                    com.gios.brightmailbox.data.Draft(
                        id = draftId(),
                        accountId = accountId,
                        to = msg.to.joinToString(", "),
                        cc = msg.cc.joinToString(", "),
                        subject = msg.subject,
                        body = msg.body,
                        inReplyTo = msg.inReplyTo,
                        references = msg.references,
                        threadId = msg.threadId,
                        updatedAt = System.currentTimeMillis(),
                    ),
                    msg.files,
                    why,
                )
            }
            if (id != 0L) onQueued(id)
            said("No connection. It will go out on the next check.")
            if (id != 0L) go(Screen.Home)
        }
        _work.value = null
        _sending.value = false
    }

    /* ------------------------------------------------------------------- settings */

    fun setRation(r: Ration) {
        repo.ration = r
        refreshRation()
    }

    /**
     * Change how much history a first sync reads.
     *
     * Choosing a bigger number is a request for the mail that number describes, so it runs
     * the deep sync again rather than waiting for the next fresh install. Choosing a
     * smaller one deletes nothing: what has been fetched stays.
     */
    fun setDepth(d: Depth) {
        val deeper = d.perAccount > repo.depth.perAccount
        repo.depth = d
        if (deeper && repo.auth.isSignedIn) firstSync()
    }

    /**
     * Give a service its OAuth client id from the phone.
     *
     * A build with no id in it has a dead ADD button, and the id is not a secret — it is
     * the public half of a registration anyone can make in three minutes. Typing it here
     * is the difference between "rebuild the app" and "sign in", which matters because the
     * person holding the phone is rarely the person holding the build.
     */
    fun setClientId(service: com.gios.brightmailbox.auth.Service, raw: String) =
        viewModelScope.launch {
            if (repo.auth.setClientId(service, raw)) {
                refreshAccounts()
                said("Saved. Now sign in.")
                go(Screen.Setup)
            } else {
                said("That is not a client id. It looks like 8-4-4-4-12 characters.")
            }
        }

    fun renameAccount(id: String, name: String) {
        repo.auth.setName(id, name)
        refreshAccounts()
        go(Screen.Settings)
    }

    /** Remove a mailbox. Its mail goes with it — the rows are keyed by account. */
    fun forgetAccount(id: String) = viewModelScope.launch {
        repo.auth.forget(id)
        runCatching { repo.dao.deleteAccount(id) }
        repo.forgetCheckpoint(id)
        refreshAccounts()
        if (repo.auth.isSignedIn) go(Screen.Settings) else go(Screen.Setup)
    }
}

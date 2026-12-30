package io.freemytv;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Matrix;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.hardware.usb.UsbManager;
import android.media.tv.TvInputManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserHandle;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Choreographer;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * The home screen, styled after the Apple TV app with the macOS 27 glass:
 *  - at the top left, the "For You" title and the tabs (Explore, Movies, Shows); at the top right, icon-only glass
 *    buttons (Live TV, HDMI Inputs, Settings), with the focused one's name below it, and the small crypto quotes
 *    (logo + price) at the right end of the tab row;
 *  - three cards with the titles recommended for right now in the selected tab (Recs, from TMDB); the background is
 *    the focused card's photo, heavily blurred and almost white (Backdrop); without picks, one of your own photos
 *    (Photos) the same way, or else a light gradient;
 *  - at the bottom, the glass shelf with the apps (icons in each brand's color, like the tvOS Dock; the focused one
 *    grows);
 *  - ↓ on the shelf: everything moves up and the bottom drawer appears (inputs, shortcuts, weather for the next hours or days
 *    and quotes with the 24 h change); the background lightens (darkens at night). ↑ or Back closes it;
 *  - from sunset to sunrise, a night look: dark background, smoked glass and white text.
 * Measurements are in a 1920×1080 space (k = width / 1920). The screen is split into layers so the TV's weak GPU only
 * redraws what changed.
 */
final class HomeView extends ViewGroup implements Choreographer.FrameCallback, HomeData.Listener, Recs.Listener {
    // tvOS grid (Human Interface Guidelines): content inside the safe area, 80 px from the sides and 60 from top and
    // bottom; 40 px between items; 7 columns of 217 px (the apps). The shelf glass extends 36 px past the tiles (the
    // same padding on all four sides) and the tile corners are concentric with it (glass radius = radius + padding).
    private static final float MARGIN = 80, CONTENT_R = 1840;
    // Hero, anchored at the bottom (a two-line title grows upward).
    private static final float HERO_TITLE_W = 900;
    // Shelf: tiles with corners concentric with the glass (glass radius = tile radius + padding).
    // Shelf like the tvOS 27 Dock: icons in each brand's color, 48 apart, and the glass bar hugging them with 40 of
    // padding (the focused icon grows 20% without touching its edge). The icons are 16:9, the shape of the apps' TV
    // banners, so those are never stretched: up to 224 × 126, 178 × 100 with eight apps, 133 × 75 with ten
    // (HomeApps.shelfVisible; past that the shelf scrolls).
    private static final float SHELF_PAD = 40, TILE_GAP = 48;
    private static final float TILE_RADIUS = 22;
    // Tile focus (Apple TV style): it grows from the center and its shadow drops (it "rises" toward the viewer).
    private static final float FOCUS_GROW = 0.2f;
    // Corner capsule.
    // Corner capsule: the height and top offset of the tvOS tab bar (68 and 46).
    private static final float CAPSULE_TOP = 46, CAPSULE_H = 68, BUTTON = 56;
    // Bottom drawer (measured with it open; everything moves up by SHIFT).
    private static final float SHIFT = 560, ROW_TITLE = 518, ROW_TOP = 540, ROW_H = 126, CARDS_TOP = 708, CARDS_H = 300;
    // "All Apps" sheet.
    private static final int COLUMNS = 5, VISIBLE_ROWS = 3;
    private static final float GRID_W = 300, GRID_H = 169, GRID_GAP = 40, GRID_ROW = 239, GRID_TOP = 196, GRID_RADIUS = 22;
    private static final int SMOKE = 0xFF111113, INK = 0xFF1C1C1E, WHITE = 0xFFF5F5F7;
    private static final int UP_COLOR = 0xFF30D158, DOWN_COLOR = 0xFFFF453A;
    private static final long TOAST_MS = 6000, FADE_MS = 800;
    /** Blur radii of the shadow and shadowDeep paints (Shadows needs them to draw the same blur on older TVs). */
    private static final float SHADOW_BLUR = 26, DEEP_BLUR = 30;
    private static final int SKY = 0, HERO = 1, STATUS = 2, PLATTER = 3, TILES = 4, DRAWER = 5, SHEET = 6, TOAST = 7, MENU = 8, RECENT = 9;
    private static final int Z_STATUS = 0, Z_HERO = 1, Z_SHELF = 2, Z_DRAWER = 3;
    private static final ExecutorService LOADER = Executors.newSingleThreadExecutor();
    // Light design (the L_ constants): title, tab bar, three recommendation cards and the shelf.
    // The tab bar is a 68 px capsule; the cards sit on the 5-column grid (the wide one spans 3).
    private static final float L_TITLE_BASE = 130, L_TABBAR_TOP = 158, L_TABBAR_H = 68, L_CARDS_TOP = 262, L_CARD_H = 442;
    private static final float WATCH_GAP = 40;
    private static final float L_TALL_W = 320, L_CARD_GAP = 40, L_BUTTON = 68, L_BUTTON_GAP = 20, L_BUTTON_CY = 103;
    private static final float L_STATUS = 25, L_STATUS_GAP = 22;
    private static final String[] STATUS_SYMBOLS = {"wifi", "ethernet", "bluetooth", "usb"};
    private static final float L_PLATTER_TOP = 844, L_TILE_H = 126;   // this fork: 30 lower (was 814), more room above
    private static final float L_DATE_BASE = 330, L_CLOCK_BASE = 540, L_WEATHER_BASE = 626, L_QUOTES_BASE = 694;
    private static final int L_INK = 0xFF1D1D1F, L_DIM = 0xFF6E6E73, L_FAINT = 0xFF8E8E93;
    private static String[] tabs;
    private static int tabsGeneration = -1;
    private static final String[] TAB_KIND = {null, "movie", "tv"};
    /** Live TV (this fork): a fourth tab that opens LiveTvActivity instead of showing picks. */
    private static final int LIVE_TAB = 3, TABS = 4;
    private static final int Z_TOP = 4, Z_CARDS = 5, Z_WATCH = 6;
    /** Today's games (this fork): the panel holds the focus, and the arrows scroll it. */
    private static final int Z_GAMES = 12;
    /** The clock, weather and news on the left (this fork): a stop on the way up and down; right goes to the games. */
    private static final int Z_INFO = 13;
    private final RectF infoCard = new RectF();

    private final Activity activity;
    private final Scene scene = new Scene();
    private final HomeData data;
    private final Recs recs;
    private final NowPlaying.Watch playing;
    private final Click click;
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** The background follows the focused pick once it has been there this long (see bgFollow). */
    private static final long BG_FOLLOW_MS = 500;
    private final SharedPreferences ui;
    private final TvInputManager tvInputs;
    private final ConnectivityManager connectivity;
    private final BluetoothAdapter bluetooth;
    private boolean networkRegistered, devicesRegistered, mediaRegistered;
    private int network;   // 0 = not connected, 1 = Wi-Fi, 2 = Ethernet
    private boolean bluetoothConnected, usbConnected;
    /** The status layer spans the screen while the icons are on (they sit at the left); off, it keeps its old width. */
    private boolean statusWide;
    private final Spoken spoken = new Spoken(this, new Spoken.Source() {
        @Override public void items(List<Integer> out) { a11yItems(out); }
        @Override public String text(int id) { return a11yText(id); }
        @Override public boolean bounds(int id, Rect out) { return a11yBounds(id, out); }
        @Override public int focused() { return a11yFocused(); }
        @Override public void focus(int id) { a11yFocus(id); }
        @Override public void click(int id) { if (recentsOpen()) recents.openFocused(); else activate(); }
        @Override public boolean clickable(int id) { return (id - 1) / 1000 != WIDGETS; }
        @Override public boolean holdable(int id) { return a11yHolds(id); }
        @Override public void hold(int id) { if (recentsOpen()) recents.closeFocused(); else if (sheetOpen) a11yHold(); else if (canShelfMenu()) showShelfMenu(); else if (canReorder()) startReorder(); else showMenu(); }
    });
    private final RectF a11yRect = new RectF();
    private final Layer sky, heroLayer, status, platter, tiles, drawerLayer, sheetLayer, toastLayer, menuLayer, recentLayer;
    private RecentApps recents;
    private int zone = Z_SHELF;

    // Night look (like Apple's "Automatic" appearance): darker from sunset to sunrise, with a 2 s transition.
    private static final long NIGHT_MS = 2000;
    private boolean nightTarget;
    private float night, nightFrom;     // 0 = day, 1 = night
    private long nightAt;
    private final int[] glassNight = new int[Backdrop.GW * Backdrop.GH], frostNight = new int[Backdrop.FW * Backdrop.FH];
    private final int[] neutralGlassPx = new int[Backdrop.GW * Backdrop.GH], neutralFrostPx = new int[Backdrop.FW * Backdrop.FH];
    private boolean nightPair;          // the glass holds both photos (day and night), blended by `night`
    private Shader nightGradient;

    // At the top: tabs (0 to 2) and icon-only buttons (3 to 5); the three cards
    private int tab, topIndex, cardIndex;
    private int widgetIndex;    // with TalkBack on, the drawer's weather (0) or quotes (1) card can take the focus
    private List<Recs.Pick> cards = new ArrayList<>();
    // The three tabs, then the round buttons at the top right (up to HomeApps.MAX_TOP).
    private final Spring[] topFocus = new Spring[TABS + HomeApps.MAX_TOP];
    private final RectF[] topRects = new RectF[TABS + HomeApps.MAX_TOP];
    private final Spring[] cardFocus = new Spring[Recs.MAX_CARDS];
    /** How open (wide) each card is: 1 for the one at cardIndex, 0 for the others; the widths always add up to the same. */
    private final Spring[] cardOpen = new Spring[Recs.MAX_CARDS];
    /** Picks per tab (Prefs.cards()), read when the cards update, not on every frame. */
    private int cardSlots = 3;
    /** The row scrolls in whole cards: the focused one stays among the first three. */
    private final Spring cardScroll = new Spring(0.32f, 0.78f, 0);
    // Settings > Top of the screen: the picks (above), what you were watching in your apps (a row of 16:9 cards that
    // scrolls, Z_WATCH) or nothing. Its texts are measured once per list and its pictures decoded once (WatchArt), so
    // drawing the row costs no more than the picks.
    private String topMode = Prefs.TOP_PICKS;
    private List<WatchNext.Item> watching = new ArrayList<>();
    private final Spring[] watchFocus = new Spring[WatchNext.MAX];
    private final Spring watchScroll = new Spring(0.32f, 1f, 0);
    private int watchIndex;
    private boolean watchAllowed = true;
    private boolean watchLoaded;   // read at least once: before that, no "nothing half-watched"
    private String[] watchTitles, watchMetas;
    private float watchTextsK;
    private int watchTextsGen = -1;
    private LinearGradient watchSheen, watchRim;   // focus sheen and rim, made once per card size (not per frame)
    private float watchShaderW;
    private WatchArt watchArt;
    // Holding OK on a card: a small menu (hide it, open the app, cancel) on its own layer, drawn only while it shows.
    private static final float MENU_W = 720, MENU_PAD = 44, MENU_INSET = 16, MENU_ROW = 76, MENU_STEP = 80, MENU_R = 36;
    private final Spring menu = new Spring(0.26f, 0.86f, 0), menuPick = new Spring(0.22f, 0.9f, 0);
    private String[] menuOptions = new String[3];
    private final RectF menuPanel = new RectF();
    private final Set<String> hiddenNow = new HashSet<>();   // hidden this session (a reload already under way may not know)
    private boolean menuOpen;
    private int menuIndex;
    private WatchNext.Item menuItem;
    private HomeApps.Item menuApp;   // this fork: the menu of a held app in All Apps (shelf, uninstall, cancel)
    private int menuRed;             // the destructive option, drawn red
    private int[] menuActs = new int[0];   // what each option of the app menu does (ACT_*)
    private boolean menuFromShelf;   // the app menu was opened on the shelf (else in All Apps)
    private static final int ACT_SHELF = 0, ACT_UNINSTALL = 1, ACT_CANCEL = 2, ACT_MOVE = 3, ACT_OFF_SHELF = 4, ACT_HIDE = 5,
            ACT_UNHIDE = 6;
    private static final int MENU_ROWS = 9;   // this fork: a longer menu (the teams) scrolls
    private int menuFirst;           // the first option in view
    private int menuFilter;          // the games filter's menu: 0 not it, 1 what to filter, 2 the leagues, 3 the teams
    private final Set<Integer> menuChecked = new HashSet<>();   // the options in use now, with a check mark
    private String menuTitle = "", menuSub = "";
    private float menuOptionsTop;
    private Paint menuTitlePaint, menuSubPaint, menuOptionPaint;
    private final RectF[] cardRects = new RectF[Recs.MAX_CARDS];
    private final List<HomeApps.Item> lightButtons = new ArrayList<>();
    private Paint lTitle, lTab, lTabOn, lCardTitle, lCardMeta, lQuote, lTip, lDate, lClock, lWeather, lClockQuote;
    private Shader lightGradient, dayGlow, nightGlow;
    // This fork's background colours (the glow over each is drawn apart).
    private static final int DAY_TOP = 0xFFDCEBFF, DAY_BOTTOM = 0xFFEFE6FF, NIGHT_TOP = 0xFF0E1A3D, NIGHT_BOTTOM = 0xFF060A18;
    // Continue Watching: the background takes the focused card's colour (worked out once per picture, WatchArt), easing
    // from one to the next. Drawn as a plain fill under a fixed shade, so a colour change creates nothing per frame.
    // Until the first picture's colour is in (a cold start reads the list and the pictures), the tint is a cool grey,
    // so the background and the glass already look as they will and only ease to the card's colour.
    private static final int TINT_WAIT = 0xFF8C93A0;
    private Shader tintShade;
    private int tintFrom = TINT_WAIT, tintTo = TINT_WAIT;
    private boolean tinted;   // a card's colour is in (else TINT_WAIT)
    private final Spring tintMix = new Spring(0.7f, 1f, 1);
    // The glass (shelf, drawer) reads that same colour: two flat images blended while it eases (Android 13+, where the
    // glass reads images), so nothing is made per frame. On older TVs the glass is a flat fill of glassLight().
    private int[] tintGlassPx;
    private boolean glassEasing;

    // Shelf
    private List<HomeApps.Item> shelf = new ArrayList<>();
    private Spring[] tileFocus = new Spring[0];
    private RectF[] tileRects = new RectF[0];
    private final Map<String, Bitmap> crispLogos = new HashMap<>();   // logos already sized for the focused tile
    /** Each app's tile like its Apple TV icon: brand colors (top, bottom) and logo (0 = as is, 1 = white, 2 = dark). */
    private static final Map<String, int[]> TILE_STYLE = new HashMap<>();
    static {
        TILE_STYLE.put("netflix", new int[] {0xFF0A0A0A, 0xFF000000, 0});
        TILE_STYLE.put("youtube", new int[] {0xFF1C1C1E, 0xFF09090A, 0});
        TILE_STYLE.put("globoplay", new int[] {0xFFFF8A1F, 0xFFFF2D5A, 1});
        TILE_STYLE.put("prime", new int[] {0xFF2AA8FF, 0xFF0A68D4, 1});
        TILE_STYLE.put("disney", new int[] {0xFF173584, 0xFF08143F, 0});
        TILE_STYLE.put("max", new int[] {0xFF5C30E8, 0xFF221684, 0});
        TILE_STYLE.put("appletv", new int[] {0xFF1C1C1E, 0xFF000000, 0});
    }
    private final android.graphics.PorterDuffColorFilter whiteLogo =
            new android.graphics.PorterDuffColorFilter(0xFFFFFFFF, android.graphics.PorterDuff.Mode.SRC_IN);
    private final RectF platterRect = new RectF();
    private int shelfIndex;
    /** The first app the shelf shows: with more apps than fit, it scrolls with the focus. */
    private int shelfFirst;
    private int recentVersion;   // Recent.version when the shelf was last put in "Last opened first" order
    private final int shelfVisible;

    // Moving shelf apps or top buttons: hold OK, then ← → move it, OK drops it, Back cancels. The
    // lifted tile wiggles; the others slide to their new places (each slot's x offset is a spring that returns to 0).
    private static final long HOLD_MS = 500, WIGGLE_MS = 300;
    private static final float LIFT_GROW = 0.08f, WIGGLE_DEG = 1.5f;
    private boolean reordering, reorderTop, reorderAnim, okHeld, holdArmed;
    private int orderRevision, pendingOrderSaves;
    private int liftIndex = -1;
    private long reorderAt;
    private float wiggle;
    private Spring[] tileSlide = new Spring[0];
    private final Spring[] topSlide = new Spring[HomeApps.MAX_TOP];
    private final Spring moveLift = new Spring(0.3f, 0.72f, 0);
    private List<HomeApps.Item> reorderOrigin;
    private final Runnable holdStart = () -> { if (this.okDown && this.holdArmed) hold(); };

    // Corner capsule
    private List<HomeApps.Item> statusItems = new ArrayList<>();
    private Spring[] statusFocus = new Spring[0];
    private RectF[] statusRects = new RectF[0];
    private final RectF capsuleRect = new RectF();
    private float capsuleInfoW;
    private int statusIndex;

    // Hero and background
    private List<Recs.Pick> picks = new ArrayList<>();
    private int pickIndex, heroSlide = 1;
    private Hero hero, heroFrom;
    private long heroFadeAt, bgFadeAt;
    private final Spring heroFocus = new Spring(0.28f, 0.85f, 0);
    private final RectF heroButton = new RectF();
    private Backdrop bgFrom, bgTo;     // null = gradient (no photo)
    private final int[] frostMix = new int[Backdrop.FW * Backdrop.FH];

    // Bottom drawer
    private List<HomeApps.Item> drawerItems = new ArrayList<>();
    private int drawerInputs;          // how many leading items are inputs (the rest are shortcuts)
    private int drawerHome;            // where the Home Assistant tiles start (the list's size without them)
    private Spring[] drawerFocus = new Spring[0];
    private RectF[] drawerRects = new RectF[0];
    private final RectF weatherCard = new RectF(), quotesCard = new RectF();
    private final Spring drawer = new Spring(0.46f, 0.92f, 0);
    private boolean drawerOpen;
    private int drawerIndex;

    // "All Apps" sheet
    private List<HomeApps.Item> others = new ArrayList<>();
    private Spring[] gridFocus = new Spring[0];
    private String[] gridLabels;
    private final Spring sheet = new Spring(0.38f, 0.9f, 0);
    private final Spring scroll = new Spring(0.34f, 1f, 0);
    private final RectF focusedCell = new RectF();
    private boolean sheetOpen, shelfEdited;
    private int gridIndex;
    private long toggledAt;

    // Toasts
    private final ArrayDeque<String> toasts = new ArrayDeque<>();
    private StaticLayout toast;
    private long toastAt;

    // Frames
    private boolean running, tilesDirty, statusDirty, heroDirty, drawerDirty, gridDirty, motionDirty = true;
    private boolean drawerWasMoving, idle;
    private long lastNanos, resumedAt, lastStep;
    private static final long BURST_MS = 1500;
    private int w, h;
    private float k = 1;
    // Today's games (this fork): a panel at the right of the clock (Games, ESPN's scoreboard).
    private final Games games = Games.get();
    // Recent news in a band above the app shelf (News: Google News for Brazil), in its own small view (NewsTicker).
    private final News news = News.get();
    private final NewsTicker ticker;
    private boolean tickerWanted;   // the clock shows and there's room: updateMotion hides it while the drawer covers
    // The city over the date (CityLabel: the weather's city, "São José dos Campos/SP").
    private Paint lCity;
    private String cityLine = "";
    private Paint gTitle, gStatus, gLeague, gChannel, gVenue, gTeam, gScore, gLogo, gDot, gRow, gRing, gTrack;
    private final RectF gamesCard = new RectF(), gLogoRect = new RectF();
    private Paint gTint, gAdd, gGlow;   // this fork: the sky over the games panel by day
    private float gTintTop = -1, gTintBottom = -1, gTintDay = -1;
    private List<Games.Game> gShown = java.util.Collections.emptyList();
    private String[] gHome = new String[0], gAway = new String[0], gScores = new String[0], gLeagues = new String[0];
    private String[] gChannels = new String[0];
    private String[] gVenues = new String[0];
    private int gCount, gScroll, gVisible;
    /** Where the focus is in the panel: the list, the filter's button or the refresh button. */
    private static final int G_BLUE = 0xFF0071E3;   // the games card's buttons that open a table (white text on it: 4.7:1)
    private static final int G_LIST = 0, G_FILTER = 1, G_TABLE = 2, G_REFRESH = 3;
    /** This fork: what the panel shows: 0 the events, else a table (Standings) plus 1. Its button turns to the last one. */
    private final Standings standings = Standings.get();
    private int gView = -1, gLastTable = 1, tScroll;   // -1: not read from Prefs yet
    private static final float T_HEAD = 30, T_ROW = 44, T_GAP = 4;
    private static final int T_VISIBLE = 10;
    private Paint tName, tValue, tHead;
    private final RectF gTableRect = new RectF();
    private int gFocus;
    private float gRowH = G_ROW;   // every row as tall as the fullest one, so the panel keeps its size while it scrolls
    private boolean gLoading;      // the refresh button was pressed: "…" until the answer
    private String gUpdated = "";
    private Paint gButton, gTime;
    private final RectF gFilterRect = new RectF(), gRefreshRect = new RectF();
    private String gHeading = "";
    private String clockText = "", dateText = "", weatherLine = "", weatherHighLow = "";
    private boolean weatherTwoLines;   // the high and low under the condition: together they'd run under the games panel
    /** Centered at the top (this fork): good morning, afternoon, evening or "madrugada", by the hour. */
    private String greeting = "", birthday = "";   // birthday: the line under it (Birthdays)
    private Paint lGreeting, lBirthday;
    /** "Off in 42 min" next to the round buttons while the sleep timer runs (Settings > Sleep Timer); "" otherwise. */
    private String sleepText = "";
    private long weatherLineAt = -1;
    private int weatherLinePrefs = -1;
    private String weatherLineLanguage = "";
    private long clockMinute = -1;
    private boolean okDown, backDown;
    private float touchX, touchY;
    private final RectF hitBox = new RectF();   // the mouse's hit tests (menu rows, Continue Watching cards)

    private Paint labelPaint, metaPaint, clockPaint, buttonPaint, capsuleText, tipPaint, quotePaint, staleQuote;
    private Paint rowTitle, drawerLabel, cardTitle, cardText, cardDim, cardDimRight, rainPaint, bigTemp, hourPaint, hourTemp, dayLow;
    private Paint pricePaint, changePaint, sheetTitle;
    private TextPaint titlePaint, gridLabel, toastPaint;
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint imagePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowSoft = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowDeep = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Shadows shadows = new Shadows();
    private final Matrix imageMatrix = new Matrix();
    private final Paint imageFill = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint veil = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tileFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF tmp = new RectF(), cell = new RectF(), screen = new RectF();
    private final TextPaint fitPaint = new TextPaint();
    private final RectF gridCell = new RectF();
    private LinearGradient[] tileShaders = new LinearGradient[0];
    private LinearGradient tileGlow, cardSheen;
    private float tileShaderH, cardSheenH;
    private LinearGradient[] lightSheens = new LinearGradient[0], lightRims = new LinearGradient[0];
    private android.graphics.ColorFilter veilFilter;
    private float veilAmount = -1;
    private int veilColor;
    private HomeData.Weather textWeather;
    private long textPricesAt = -1, textMinute = -1, textRainMinute = -1;
    private int textPrefs = -1;
    private boolean clock24;
    private String textLanguage;
    private String weatherTitle, nowTemp, highLow, rainText, sunriseText, sunsetText, staleText;
    private final String[] hourText = new String[6], hourTempText = new String[6];
    private final String[] dayText = new String[5], dayMaxText = new String[5], dayMinText = new String[5];
    private boolean textDays;   // the weather card shows the next days (Home Settings → Forecast) and has them
    private final String[] priceText = new String[HomeData.COINS.length], changeText = new String[HomeData.COINS.length];

    /** What the hero shows: a recommendation or, without any, the date, the time and the weather. */
    private static final class Hero {
        String label = "", title = "", meta = "";
        boolean clock, button;
        int dots, dot;
        StaticLayout titleLayout;

        boolean sameText(Hero o) {
            return o != null && clock == o.clock && label.equals(o.label) && title.equals(o.title) && meta.equals(o.meta);
        }
    }

    /** One layer of the screen. It draws in full-screen coordinates: the glass needs each pixel's real position. */
    private final class Layer extends View {
        private final int kind;

        Layer(Context c, int kind) {
            super(c);
            this.kind = kind;
        }

        @Override protected void onDraw(Canvas c) {
            if (labelPaint == null) return;
            c.translate(-getLeft(), -getTop());
            // The layer may be shifted (bottom drawer): the glass reads the background from where it really is. The
            // drawer and the top buttons are always drawn as if resting in place (they are only visible there and are
            // not redrawn while they move).
            scene.setOffset(0, kind == DRAWER || kind == STATUS ? 0 : getTranslationY());
            shadows.dither = dark() > 0.5f;
            switch (kind) {
                case SKY: drawSky(c); break;
                case HERO: drawLightTop(c); break;
                case STATUS: drawLightButtons(c); break;
                case PLATTER: drawPlatter(c); break;
                case TILES: drawTiles(c); break;
                case DRAWER: drawDrawer(c); break;
                case SHEET: drawSheet(c); break;
                case MENU: drawMenu(c); break;
                case RECENT: if (recents != null) recents.draw(c, w, h); break;
                default: drawToast(c); break;
            }
            scene.setOffset(0, 0);
        }
    }

    private final Runnable reloadSoon = this::reload;
    private static final long APPS_MAX_AGE_MS = 15 * 60_000;
    private final LauncherApps launcherApps;
    private boolean appsStale = true;
    private int appsVersion, appsGeneration;
    private long appsAt;

    private final TvInputManager.TvInputCallback inputCallback = new TvInputManager.TvInputCallback() {
        @Override public void onInputStateChanged(String inputId, int state) { reloadSoon(); }
        @Override public void onInputAdded(String inputId) { reloadSoon(); }
        @Override public void onInputRemoved(String inputId) { reloadSoon(); }
    };

    private void reloadSoon() {
        handler.removeCallbacks(reloadSoon);
        handler.postDelayed(reloadSoon, 500);
    }

    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            setNetwork(caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? 2
                    : caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? 1 : 0);
        }

        @Override public void onLost(Network network) {
            setNetwork(0);
        }
    };

    /** Wi-Fi or Ethernet, for the icon at the top; none when the TV has no network. */
    private void setNetwork(int type) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {   // Android 7.1's callback
            handler.post(() -> setNetwork(type));
            return;
        }
        if (type == network) return;
        network = type;
        status.invalidate();
    }

    private final BroadcastReceiver deviceCallback = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            updateDevices();
        }
    };

    /** The drive broadcasts, in a filter of their own (see startStatus). */
    private final BroadcastReceiver mediaCallback = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            updateDevices();
        }
    };

    /**
     * Bluetooth (when something is connected) and a USB drive, for the icons at the top. Only the audio profiles count:
     * a Bluetooth remote is always connected, and its HID connection would keep the icon on for good. The queries go to
     * LOADER: a Bluetooth remote that reconnects on the first key press after a while would otherwise pay for the
     * profile states, the storage volumes and the binder calls on that very press.
     */
    private void updateDevices() {
        LOADER.execute(() -> {
            boolean bt = false;
            try {
                if (bluetooth != null && bluetooth.isEnabled()) {
                    bt = bluetooth.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED
                            || bluetooth.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED;
                }
            } catch (RuntimeException ignored) {
            }
            boolean drive = false;
            try {
                StorageManager sm = (StorageManager) getContext().getSystemService(Context.STORAGE_SERVICE);
                if (sm != null) {
                    for (StorageVolume v : sm.getStorageVolumes()) {
                        // Only a mounted one: #192's unmounted drive doesn't show.
                        if (v.isRemovable() && Environment.MEDIA_MOUNTED.equals(v.getState())) {
                            drive = true;
                            break;
                        }
                    }
                }
            } catch (RuntimeException ignored) {
            }
            boolean btOn = bt, driveOn = drive;
            handler.post(() -> setDevices(btOn, driveOn));
        });
    }

    private void setDevices(boolean bt, boolean drive) {
        if (bt == bluetoothConnected && drive == usbConnected) return;
        bluetoothConnected = bt;
        usbConnected = drive;
        status.invalidate();
    }

    /** Reads the icons' state and listens for changes only while the setting is on (nothing runs with it off). */
    private void startStatus() {
        if (!Prefs.statusIcons()) return;
        updateDevices();
        // The registration hands the current network over at once, so the first read is this callback. With no
        // network at all it hands nothing, and the icon would keep the one from before the pause (Wi-Fi turned off).
        if (connectivity != null && !networkRegistered) {
            try {
                if (connectivity.getActiveNetwork() == null) setNetwork(0);
                if (Build.VERSION.SDK_INT >= 26) connectivity.registerDefaultNetworkCallback(networkCallback, handler);
                else connectivity.registerDefaultNetworkCallback(networkCallback);   // on its own thread (setNetwork)
                networkRegistered = true;
            } catch (RuntimeException ignored) {
            }
        }
        if (!devicesRegistered) {
            IntentFilter f = new IntentFilter();
            f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            f.addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED);
            f.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            // Headphones connect their link first and the audio a moment later; with a Bluetooth remote already
            // connected the adapter's own state doesn't change then, so the profiles' broadcasts say it.
            f.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
            f.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
            f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
            f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            try {
                if (Build.VERSION.SDK_INT >= 33) getContext().registerReceiver(deviceCallback, f, Context.RECEIVER_NOT_EXPORTED);
                else getContext().registerReceiver(deviceCallback, f);
                devicesRegistered = true;
            } catch (RuntimeException ignored) {
            }
        }
        // A mounted drive's broadcast carries a file:// URI: in the same filter as the Bluetooth actions it would make
        // those never match (they have no data), so it gets a filter of its own.
        if (!mediaRegistered) {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_MEDIA_MOUNTED);
            f.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
            f.addAction(Intent.ACTION_MEDIA_EJECT);
            f.addAction(Intent.ACTION_MEDIA_REMOVED);
            f.addDataScheme("file");
            try {
                if (Build.VERSION.SDK_INT >= 33) getContext().registerReceiver(mediaCallback, f, Context.RECEIVER_NOT_EXPORTED);
                else getContext().registerReceiver(mediaCallback, f);
                mediaRegistered = true;
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void stopStatus() {
        if (connectivity != null && networkRegistered) {
            try {
                connectivity.unregisterNetworkCallback(networkCallback);
            } catch (RuntimeException ignored) {
            }
            networkRegistered = false;
        }
        if (devicesRegistered || mediaRegistered) {
            // Registered once per filter, so unregistered once per filter.
            if (devicesRegistered) {
                try {
                    getContext().unregisterReceiver(deviceCallback);
                } catch (RuntimeException ignored) {
                }
                devicesRegistered = false;
            }
            if (mediaRegistered) {
                try {
                    getContext().unregisterReceiver(mediaCallback);
                } catch (RuntimeException ignored) {
                }
                mediaRegistered = false;
            }
        }
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            wake();
            playing.start();   // the listener allowed after the screen showed (a no-op once watching)
            data.refreshIfStale();
            recs.refreshIfStale();
            checkNotices();
            updatePalette();
            checkNight(true);
            updatePicks();      // new ones every hour
            updateSleep();
            updateTicker();     // its colors follow the night, and it hides where the quotes or what's playing show
            if ((zone == Z_INFO || zone == Z_GAMES) && !clockMode()) {   // the clock went (picks on): the focus too
                zone = Z_SHELF;
                retarget(false);
            }
            handler.postDelayed(this, 15_000);
        }
    };

    HomeView(Activity a) {
        super(a);
        activity = a;
        data = HomeData.get(a);
        recs = Recs.get(a);
        playing = new NowPlaying.Watch(a, this::onPlaying);
        click = new Click(a);
        shelfVisible = HomeApps.shelfVisible(a);
        ui = a.getSharedPreferences("home-ui", Context.MODE_PRIVATE);
        tvInputs = (TvInputManager) a.getSystemService(Context.TV_INPUT_SERVICE);
        connectivity = (ConnectivityManager) a.getSystemService(Context.CONNECTIVITY_SERVICE);
        BluetoothManager bm = (BluetoothManager) a.getSystemService(Context.BLUETOOTH_SERVICE);
        bluetooth = bm == null ? null : bm.getAdapter();
        launcherApps = (LauncherApps) a.getSystemService(Context.LAUNCHER_APPS_SERVICE);
        try {
            if (launcherApps != null) launcherApps.registerCallback(packages, handler);
        } catch (RuntimeException e) {   // some projectors (Rockchip rk3566 HY300) ship without the launcherapps service
            AppLog.w("no app-change callback: " + e.getMessage());
        }
        setFocusable(true);
        sky = new Layer(a, SKY);
        heroLayer = new Layer(a, HERO);
        status = new Layer(a, STATUS);
        platter = new Layer(a, PLATTER);
        tiles = new Layer(a, TILES);
        drawerLayer = new Layer(a, DRAWER);
        sheetLayer = new Layer(a, SHEET);
        toastLayer = new Layer(a, TOAST);
        menuLayer = new Layer(a, MENU);
        recentLayer = new Layer(a, RECENT);
        // Hardware layers on the GPU: only the one that changed is redrawn; moving, fading and scaling stay cheap.
        // Not on Android 8 to 11: on older GPUs (a Mi Box 3's Mali-450) redrawing and compositing a big layer on every
        // frame cost more than drawing straight to the screen (measured: focus on the picks 33 → 12 ms a frame, the
        // drawer 19 → 17 ms).
        for (View v : new View[] {heroLayer, status, platter, tiles, drawerLayer, sheetLayer}) v.setLayerType(Ui.LEGACY ? LAYER_TYPE_NONE : LAYER_TYPE_HARDWARE, null);
        for (View v : new View[] {sky, heroLayer, status, platter, tiles, drawerLayer, sheetLayer, menuLayer, toastLayer, recentLayer}) {
            v.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);   // TalkBack reads the items (Spoken)
            addView(v);
        }
        ticker = new NewsTicker(a);
        ticker.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        ticker.setVisibility(INVISIBLE);
        addView(ticker, indexOfChild(heroLayer) + 1);
        setContentDescription("Free My TV");
        recentLayer.setVisibility(INVISIBLE);
        drawerLayer.setVisibility(INVISIBLE);
        menuLayer.setVisibility(INVISIBLE);
        for (int i = 0; i < topFocus.length; i++) {
            topFocus[i] = new Spring(0.26f, 0.85f, 0);
            topRects[i] = new RectF();
        }
        for (int i = 0; i < topSlide.length; i++) topSlide[i] = new Spring(0.32f, 0.86f, 0);
        for (int i = 0; i < Recs.MAX_CARDS; i++) {
            cardFocus[i] = new Spring(0.32f, 0.78f, 0);
            cardOpen[i] = new Spring(0.32f, 0.78f, i == 0 ? 1 : 0);
            cardRects[i] = new RectF();
        }
        for (int i = 0; i < watchFocus.length; i++) watchFocus[i] = new Spring(0.32f, 0.78f, 0);
        topMode = Prefs.topContent();
        watchArt = new WatchArt(a, () -> {
            heroDirty = true;
            updateTint();
            heroLayer.invalidate();
            wake();
        });
        setLightButtons(HomeApps.topButtons(null));
        recs.setLight(true);
        checkNight(false);
        sheetLayer.setVisibility(INVISIBLE);
        scene.setMotion(0.6f, 0f);
        updatePalette();
        // First time: right away (a cold start opens with the apps already there); missing logos come from reload().
        setShelf(HomeApps.shelf(a, false));
        setStatusItems(statusList(a));
        setDrawerItems(drawerList(a));
    }

    // MARK: - Lifecycle (called by HomeActivity)

    void resume() {
        if (running) return;
        running = true;
        checkNight(false);
        boolean h24 = Ui.h24();
        if (h24 != clock24) {   // 12/24 hours changed (the TV's or the Clock row's): the clock and the drawer's times again
            clock24 = h24;
            clockMinute = -1;
            textPrefs = -1;
        }
        long now = SystemClock.uptimeMillis();
        // Some remotes (Xiaomi's) send one Home press as a burst of 5 to 8, and each one pauses and resumes the home
        // screen: those after the first change nothing, so the lists are read only once.
        boolean again = resumedAt != 0 && now - resumedAt < BURST_MS;
        resumedAt = now;
        lastNanos = 0;
        lastStep = 0;
        data.addListener(this);
        recs.addListener(this);
        data.refreshIfStale();
        recs.refreshIfStale();
        Photos.importInbox(getContext(), ownReady);   // photos a computer just sent
        ImmichPhotos.syncIfDue(getContext(), ownReady);   // or a new choice from the Immich server, every 6 hours
        if (tvInputs != null) tvInputs.registerCallback(inputCallback, handler);
        startStatus();
        handler.postDelayed(tick, 15_000);
        handler.post(gamesTick);
        handler.post(newsTick);
        updateTicker();
        cityLine = CityLabel.text(getContext());   // the city may have changed in Home Settings
        CityLabel.refresh(getContext(), () -> post(() -> {
            cityLine = CityLabel.text(getContext());
            heroDirty = true;
            heroLayer.invalidate();
        }));
        playing.start();
        checkNotices();
        hiddenNow.retainAll(Prefs.watchHidden());   // Home Settings may have shown the hidden ones again
        if (Prefs.shelfRecent()) reorderRecent();
        if (!again) reload();
        updatePalette();
        updatePicks();
        updateSleep();      // a timer just set in Settings shows at once, not at the next tick
        if (allAppsOnResume) {
            allAppsOnResume = false;
            othersOnOpen = true;   // the list read by reload() above replaces the old one (an app may be gone)
            reset(false);
            openSheet();
        } else if (inputsOnResume) {
            inputsOnResume = false;
            reset(false);
            openInputs();
        } else if (sheetOpen) {
            closeSheet();
        }
        sheet.snap(sheet.target);
        motionDirty = true;
        invalidateAll();
        idle = false;
        Choreographer.getInstance().postFrameCallback(this);
        spoken.readAgain();
    }

    void pause() {
        if (!running) return;
        running = false;
        handler.removeCallbacks(bgFollow);
        cancelReorder(true);
        if (recents != null) recents.closeNow();
        handler.removeCallbacks(holdStart);
        okHeld = holdArmed = false;
        closeMenu(true);
        Choreographer.getInstance().removeFrameCallback(this);
        handler.removeCallbacks(tick);
        handler.removeCallbacks(gamesTick);
        handler.removeCallbacks(newsTick);
        handler.removeCallbacks(homeTick);
        handler.removeCallbacks(reloadSoon);
        handler.removeCallbacks(bars);
        playing.stop();
        data.removeListener(this);
        recs.removeListener(this);
        if (tvInputs != null) tvInputs.unregisterCallback(inputCallback);
        stopStatus();
    }

    void destroy() {
        pause();
        try {
            if (launcherApps != null) launcherApps.unregisterCallback(packages);
        } catch (RuntimeException ignored) {
        }
        click.release();
        watchArt.close();   // its thread is shared: nothing is left running for this view
    }

    /**
     * Starting state (Home pressed while the home screen is showing): first app focused, the first tab at its first
     * pick, drawer and sheet closed.
     */
    void reset(boolean animated) {
        wake();
        cancelReorder(!animated);
        closeMenu(!animated);
        if (recents != null) recents.close();   // Home closes Recent Apps too (twice opens it: HomeActivity)
        zone = Z_SHELF;
        shelfIndex = 0;
        cardIndex = 0;
        sheetOpen = false;
        drawerOpen = false;
        if (animated) {
            sheet.target = 0;
            drawer.target = 0;
        } else {
            sheet.snap(0);
            drawer.snap(0);
        }
        if (pickIndex != 0 && !picks.isEmpty()) {
            pickIndex = 0;
            updatePicks();
        }
        if (tab != 0) selectTab(0);
        retarget(!animated);
        motionDirty = true;
    }

    /** The round buttons at the top right (Settings > Top Buttons), with their names in the current language. */
    private void setLightButtons(List<HomeApps.Item> list) {
        if (reorderTop) cancelReorder(true);
        lightButtons.clear();
        lightButtons.addAll(list);
        if (zone == Z_TOP && topIndex >= TABS + lightButtons.size()) {
            topIndex = TABS - 1 + lightButtons.size();
            if (topIndex < TABS && !picksOn()) zone = Z_SHELF;   // without the picks the tabs can't hold focus
            else if (topIndex < TABS) selectTab(topIndex);
            retarget(true);
        }
        layoutLight();
        statusDirty = true;
    }

    /** The tab names, made again only when the language changes (they are drawn on every frame). */
    private static String[] tabs() {
        if (tabsGeneration != Ui.generation) {
            tabs = new String[] {Ui.tr("Explore"), Ui.tr("Movies"), Ui.tr("Shows"), Ui.tr("tab|Live TV")};
            tabsGeneration = Ui.generation;
        }
        return tabs;
    }

    @Override public void onData() {
        wake();
        updatePalette();
        checkNight(true);
        layoutStatus();
        heroDirty = statusDirty = drawerDirty = true;
        platter.invalidate();
    }

    @Override public void onRecs() {
        wake();
        updatePicks();
    }

    private void invalidateAll() {
        for (View v : new View[] {sky, heroLayer, status, platter, tiles, drawerLayer}) v.invalidate();
    }

    // MARK: - Size and layers

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec), height = MeasureSpec.getSize(heightSpec);
        float kk = width / 1920f;
        measure(sky, width, height);
        measure(heroLayer, width, Math.round(850 * kk));   // this fork: down to the shelf (the games panel ends at ~794)
        // The icons at the top left need the whole width; with them off the layer keeps its old size (the corner buttons
        // only), so the GPU still composites a small layer.
        statusWide = Prefs.statusIcons();
        measure(status, statusWide ? width : Math.round(1160 * kk), Math.round(240 * kk));
        // Sized to what they draw (the glass and its shadow; the grown tiles and their shadows): smaller layers are
        // cheaper for the GPU to composite on every frame of the drawer animation.
        measure(platter, width, Math.round(350 * kk));
        measure(tiles, width, Math.round(300 * kk));
        measure(drawerLayer, width, Math.round(600 * kk));
        measure(sheetLayer, width, height);
        measure(menuLayer, width, height);
        measure(toastLayer, width, Math.round(220 * kk));   // full width: a toast may sit right of a long title
        measure(recentLayer, width, height);
        setMeasuredDimension(width, height);
    }

    private static void measure(View v, int width, int height) {
        v.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int width = r - l, height = b - t;
        float kk = width / 1920f;
        sky.layout(0, 0, width, height);
        place(heroLayer, 0, 0);
        // One band across the screen, between the widgets (down to ~794) and the app shelf (from ~852).
        int tl = Math.round((MARGIN - 20) * kk), tt = Math.round(800 * kk), tr = Math.round((CONTENT_R + 20) * kk), tb = Math.round(846 * kk);
        ticker.setScale(kk);   // before layout: its fades are made at its size
        ticker.measure(MeasureSpec.makeMeasureSpec(tr - tl, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(tb - tt, MeasureSpec.EXACTLY));
        ticker.layout(tl, tt, tr, tb);
        place(status, statusWide ? 0 : width - status.getMeasuredWidth(), 0);
        place(platter, 0, Math.round(750 * kk));
        place(tiles, 0, Math.round(790 * kk));
        place(drawerLayer, 0, Math.round(470 * kk));
        sheetLayer.layout(0, 0, width, height);
        menuLayer.layout(0, 0, width, height);
        sheetLayer.setPivotX(width / 2f);
        sheetLayer.setPivotY(height / 2f);
        place(toastLayer, 0, 0);
        recentLayer.layout(0, 0, width, height);
    }

    private static void place(View v, int x, int y) {
        v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        w = width;
        h = height;
        k = w / 1920f;
        screen.set(0, 0, w, h);
        scene.setSize(w, h);
        watchArt.setScale(k);
        makePaints();
        gridLabels = null;
        clockMinute = -1;
        updateClock();
        Symbols.warm(getContext(), "bell", 26 * k);
        Symbols.warm(getContext(), "bedtime", 21 * k);   // the sleep timer's "Off in", at lQuote's size
        layoutShelf();
        layoutStatus();
        layoutDrawer();
        layoutLight();
        hero = null;
        heroFrom = null;
        // No photo yet (or none at all, in Continue Watching): the glass reads the plain background from the first frame.
        if (bgTo == null && bgFadeAt == 0) neutralGlass();
        updatePicks();
        motionDirty = true;
        wake();
    }

    private void makePaints() {
        labelPaint = Ui.text(Ui.medium, 25 * k, 0xC7FFFFFF);
        labelPaint.setLetterSpacing(0.1f);
        titlePaint = new TextPaint(Ui.text(Ui.displayMedium, 76 * k, 0xFFFFFFFF));
        titlePaint.setLetterSpacing(0.005f);
        metaPaint = Ui.text(Ui.medium, 29 * k, 0xD1FFFFFF);
        metaPaint.setLetterSpacing(0.014f);
        clockPaint = Ui.numbers(Ui.thin, 176 * k, 0xFFFFFFFF);
        clockPaint.setLetterSpacing(-0.01f);
        for (Paint p : new Paint[] {labelPaint, titlePaint, metaPaint, clockPaint}) p.setShadowLayer(22 * k, 0, 2 * k, 0x59000000);
        lTitle = Ui.text(Ui.displaySemibold, 76 * k, L_INK);
        lTitle.setLetterSpacing(0.004f);
        lTab = Ui.text(Ui.medium, 30 * k, L_DIM);
        lTabOn = Ui.text(Ui.semibold, 30 * k, L_INK);
        lCardTitle = Ui.text(Ui.semibold, 31 * k, L_INK);
        lCardTitle.setLetterSpacing(0.012f);
        lCardMeta = Ui.text(Ui.medium, 25 * k, L_DIM);
        lQuote = Ui.numbers(Ui.regular, 21 * k, L_FAINT);
        lTip = Ui.text(Ui.semibold, 25 * k, L_INK);
        lTip.setTextAlign(Paint.Align.CENTER);
        lDate = Ui.text(Ui.semibold, 34 * k, L_DIM);
        lCity = Ui.text(Ui.semibold, 34 * k, L_INK);
        lGreeting = Ui.text(Ui.displaySemibold, 56 * k, L_INK);
        lGreeting.setTextAlign(Paint.Align.CENTER);
        lBirthday = Ui.text(Ui.semibold, 30 * k, L_INK);
        lBirthday.setTextAlign(Paint.Align.CENTER);
        lClock = Ui.numbers(Ui.light, 200 * k, L_INK);
        lClock.setLetterSpacing(-0.01f);
        lWeather = Ui.text(Ui.medium, 34 * k, L_DIM);
        lClockQuote = Ui.numbers(Ui.medium, 28 * k, L_DIM);
        lightGradient = tintShade = null;
        dayGlow = nightGlow = null;
        buttonPaint = Ui.text(Ui.semibold, 29 * k, INK);
        capsuleText = Ui.numbers(Ui.medium, 29 * k, 0xF2FFFFFF);
        tipPaint = Ui.text(Ui.semibold, 25 * k, 0xF2FFFFFF);
        tipPaint.setTextAlign(Paint.Align.CENTER);
        tipPaint.setShadowLayer(16 * k, 0, 1 * k, 0x99000000);
        // Quotes: a subtle detail, smaller and dimmer than the rest.
        quotePaint = Ui.numbers(Ui.regular, 21 * k, 0xB8FFFFFF);
        quotePaint.setShadowLayer(14 * k, 0, 1 * k, 0x99000000);
        staleQuote = Ui.text(Ui.medium, 21 * k, 0x99FFFFFF);
        staleQuote.setTextAlign(Paint.Align.RIGHT);
        rowTitle = Ui.text(Ui.semibold, 25 * k, 0xB3FFFFFF);
        drawerLabel = Ui.text(Ui.medium, 23 * k, 0xEBFFFFFF);
        drawerLabel.setTextAlign(Paint.Align.CENTER);
        cardTitle = Ui.text(Ui.semibold, 25 * k, 0xB3FFFFFF);
        cardText = Ui.text(Ui.medium, 29 * k, 0xF2FFFFFF);
        cardDim = Ui.numbers(Ui.medium, 23 * k, 0xADFFFFFF);
        rainPaint = Ui.numbers(Ui.medium, 23 * k, 0xFFFFFFFF);
        rainPaint.setTextAlign(Paint.Align.RIGHT);
        cardDimRight = Ui.text(Ui.medium, 21 * k, 0x99FFFFFF);
        cardDimRight.setTextAlign(Paint.Align.RIGHT);
        gTitle = Ui.text(Ui.displaySemibold, 32 * k, L_INK);
        gTitle.setTextAlign(Paint.Align.CENTER);
        gRow = new Paint(Paint.ANTI_ALIAS_FLAG);
        gRing = new Paint(Paint.ANTI_ALIAS_FLAG);
        gRing.setStyle(Paint.Style.STROKE);
        gRing.setStrokeWidth(4 * k);
        gTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
        gTrack.setStrokeCap(Paint.Cap.ROUND);
        gTrack.setStrokeWidth(4 * k);
        gStatus = Ui.numbers(Ui.semibold, 23 * k, L_DIM);
        gLeague = Ui.text(Ui.displaySemibold, 23 * k, L_INK);
        gLeague.setTextAlign(Paint.Align.CENTER);
        gChannel = Ui.text(Ui.medium, 19 * k, L_DIM);
        gChannel.setTextAlign(Paint.Align.CENTER);
        gButton = Ui.text(Ui.semibold, 24 * k, L_INK);
        gButton.setTextAlign(Paint.Align.CENTER);
        gTime = Ui.numbers(Ui.medium, 22 * k, L_DIM);
        gTime.setTextAlign(Paint.Align.RIGHT);
        gVenue = Ui.text(Ui.medium, 21 * k, L_INK);
        gVenue.setTextAlign(Paint.Align.CENTER);
        gTeam = Ui.text(Ui.semibold, 26 * k, L_INK);
        gScore = Ui.numbers(Ui.semibold, 30 * k, L_INK);
        gScore.setTextAlign(Paint.Align.CENTER);
        tName = Ui.text(Ui.semibold, 25 * k, L_INK);
        tValue = Ui.numbers(Ui.medium, 25 * k, L_INK);
        tValue.setTextAlign(Paint.Align.CENTER);
        tHead = Ui.text(Ui.medium, 20 * k, L_DIM);
        tHead.setTextAlign(Paint.Align.CENTER);
        gLogo = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        gDot = new Paint(Paint.ANTI_ALIAS_FLAG);
        gDot.setColor(0xFFE0382E);
        fitGames();
        bigTemp = Ui.numbers(Ui.light, 100 * k, 0xFFFFFFFF);
        hourPaint = Ui.numbers(Ui.medium, 22 * k, 0xADFFFFFF);
        hourPaint.setTextAlign(Paint.Align.CENTER);
        hourTemp = Ui.numbers(Ui.medium, 26 * k, 0xF2FFFFFF);
        hourTemp.setTextAlign(Paint.Align.CENTER);
        dayLow = Ui.numbers(Ui.medium, 22 * k, 0xADFFFFFF);
        dayLow.setTextAlign(Paint.Align.CENTER);
        pricePaint = Ui.numbers(Ui.medium, 26 * k, 0xF2FFFFFF);
        pricePaint.setTextAlign(Paint.Align.RIGHT);
        changePaint = Ui.numbers(Ui.semibold, 21 * k, 0xFFFFFFFF);
        changePaint.setTextAlign(Paint.Align.CENTER);
        sheetTitle = Ui.text(Ui.displaySemibold, 40 * k, 0xFFFFFFFF);
        sheetTitle.setTextAlign(Paint.Align.CENTER);
        gridLabel = new TextPaint(Ui.text(Ui.medium, 24 * k, 0x99FFFFFF));
        gridLabel.setTextAlign(Paint.Align.CENTER);
        toastPaint = new TextPaint(Ui.text(Ui.medium, 26 * k, 0xF2FFFFFF));
        menuTitlePaint = Ui.text(Ui.semibold, 34 * k, L_INK);
        menuSubPaint = Ui.text(Ui.medium, 25 * k, L_DIM);
        menuOptionPaint = Ui.text(Ui.medium, 30 * k, L_INK);
        if (menuOpen) layoutMenu();
        shadow.setMaskFilter(new BlurMaskFilter(SHADOW_BLUR * k, BlurMaskFilter.Blur.NORMAL));
        shadowSoft.setMaskFilter(new BlurMaskFilter(12 * k, BlurMaskFilter.Blur.NORMAL));
        shadowDeep.setMaskFilter(new BlurMaskFilter(DEEP_BLUR * k, BlurMaskFilter.Blur.NORMAL));
        halo.setMaskFilter(new BlurMaskFilter(22 * k, BlurMaskFilter.Blur.NORMAL));
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(2 * k);
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(2.5f * k);
        onPlaying();   // the line fits the new size; a title that came before the first layout bounces and is said now
    }

    // MARK: - Frames: 60 per second while something moves; nothing is redrawn when still

    @Override public void doFrame(long frameTimeNanos) {
        if (!running) return;
        float dt = lastNanos == 0 ? 1 / 60f : Math.min(0.05f, (frameTimeNanos - lastNanos) / 1e9f);
        lastNanos = frameTimeNanos;
        long up = SystemClock.uptimeMillis();

        settleWhileSliding();
        boolean tilesMoving = step(tileFocus, dt);
        boolean topReorderFrame = reorderTop && reorderAnim;
        if (reorderAnim) {
            boolean moving = stepReorder(dt, up);
            if (!topReorderFrame) tilesMoving |= moving;
        }
        boolean statusMoving = step(statusFocus, dt);
        boolean heroMoving = heroFocus.step(dt);
        boolean topMoving = step(topFocus, dt) | topReorderFrame, cardsMoving = step(cardFocus, dt) | step(cardOpen, dt) | cardScroll.step(dt)
                | step(watchFocus, dt) | watchScroll.step(dt);
        boolean tintMoving = tintMix.step(dt);
        if (tintMoving) {
            sky.invalidate();
            platter.invalidate();   // the glass follows the background's colour
            heroDirty = true;       // the cards' text colours too
            statusDirty = true;     // and the corner buttons' glass, on the status layer
            if (glassEasing) scene.setGlassMix(tintMix.value);
        }
        if (topMoving) status.invalidate();
        heroMoving |= topMoving | cardsMoving;
        boolean drawerItemsMoving = step(drawerFocus, dt);
        boolean gridMoving = step(gridFocus, dt) | scroll.step(dt);
        boolean drawerMoving = drawer.step(dt);
        boolean sheetMoving = sheet.step(dt);
        boolean toastFading = tickToast(up);
        boolean heroFading = tickHeroFade(up);
        boolean bgFading = tickBackgroundFade(up);
        boolean nightMoving = tickNight(up);
        boolean menuMoving = menu.step(dt) | menuPick.step(dt);
        if (menuMoving || nightMoving && menuOpen) menuLayer.invalidate();
        else if (!menuOpen && menuLayer.getVisibility() == VISIBLE) menuLayer.setVisibility(INVISIBLE);
        boolean recentMoving = recents != null && recents.step(dt);
        if (recents != null) {
            if (recents.visible() != (recentLayer.getVisibility() == VISIBLE)) recentLayer.setVisibility(recents.visible() ? VISIBLE : INVISIBLE);
            if (recentMoving) recentLayer.invalidate();   // idle, the cards are drawn once
            setUnderRecents(recents.covering());
        }

        if (drawerMoving || sheetMoving || motionDirty) updateMotion();
        // Opening and closing the drawer only moves the cached layers: redrawing the glass on every frame made the TV
        // drop frames (measured: ~50 ms of GPU per frame). The app tiles have no glass; the top buttons fade out as
        // they rise; the drawer is drawn resting in place; the glass shelf is redrawn once the drawer stops, so the
        // glass shows the background where it ended up.
        if (tilesMoving || tilesDirty) tiles.invalidate();
        if (statusMoving || statusDirty || bgFading) status.invalidate();
        if (heroMoving || heroDirty || heroFading) heroLayer.invalidate();
        if (drawerItemsMoving || drawerDirty || bgFading) drawerLayer.invalidate();
        if (gridMoving || gridDirty) sheetLayer.invalidate();
        if (drawerMoving || bgFading) sky.invalidate();
        if (bgFading || (drawerWasMoving && !drawerMoving)) platter.invalidate();
        drawerWasMoving = drawerMoving;
        tilesDirty = statusDirty = heroDirty = drawerDirty = gridDirty = motionDirty = false;
        if (updateClock()) {
            layoutStatus();
            status.invalidate();
            if (hero != null && hero.clock) {
                refreshHero(false);
                heroLayer.invalidate();
            }
            if (clockMode()) heroLayer.invalidate();
        }

        // Busy: something is moving, or the sheet or the drawer is open.
        boolean busy = tilesMoving || statusMoving || heroMoving || drawerItemsMoving || gridMoving || drawerMoving
                || menuMoving || sheetMoving || toastFading || heroFading || bgFading || nightMoving || tintMoving || sheetOpen
                || sheet.value > 0.001f || recentMoving || drawerOpen || drawer.value > 0.001f || toast != null || !toasts.isEmpty();
        idle = !busy;
        if (busy) Choreographer.getInstance().postFrameCallback(this);
        else Choreographer.getInstance().postFrameCallbackDelayed(this, 1000);
    }

    private final int[] underState = new int[9];
    private boolean underHidden;

    /** Recent Apps covers the screen: the layers below aren't drawn (on slower TVs they cost more than the cards). */
    private void setUnderRecents(boolean covered) {
        if (covered == underHidden) return;
        underHidden = covered;
        View[] under = {sky, heroLayer, status, platter, tiles, drawerLayer, sheetLayer, menuLayer, toastLayer};
        for (int i = 0; i < under.length; i++) {
            if (covered) {
                underState[i] = under[i].getVisibility();
                under[i].setVisibility(INVISIBLE);
            } else {
                under[i].setVisibility(underState[i]);
            }
        }
    }

    private void wake() {
        if (!running || !idle) return;
        idle = false;
        lastNanos = 0;
        Choreographer.getInstance().removeFrameCallback(this);
        Choreographer.getInstance().postFrameCallback(this);
    }

    private static boolean step(Spring[] springs, float dt) {
        boolean moving = false;
        for (Spring s : springs) moving |= s.step(dt);
        return moving;
    }

    /** Drawer and sheet: the layers' positions and opacity (without redrawing their content). */
    private void updateMotion() {
        float d = drawer.value, dc = Ui.clamp(d), s = Ui.clamp(sheet.value);
        float home = 1 - s, top = home * (1 - smoothstep(0, 0.32f, dc));
        float shift = SHIFT * k;
        float lift = -d * shift;
        show(heroLayer, top, lift);
        // The news moves and fades with the clock above it; hidden (and so not drawing) while the drawer covers it.
        ticker.setTranslationY(lift);
        ticker.setAlpha(top);
        ticker.setVisibility(tickerWanted && top > 0.002f ? VISIBLE : INVISIBLE);
        show(status, top, lift);
        float shelfShown = home * (1 - smoothstep(0.2f, 0.7f, dc));   // this fork: gone while the drawer is open
        show(platter, shelfShown, lift);
        show(tiles, shelfShown, lift);
        float da = home * smoothstep(0.1f, 0.6f, dc);
        drawerLayer.setTranslationY((1 - d) * shift);
        drawerLayer.setAlpha(da);
        drawerLayer.setVisibility(da > 0.002f ? VISIBLE : INVISIBLE);
        sheetLayer.setVisibility(s > 0.001f || sheetOpen ? VISIBLE : INVISIBLE);
        sheetLayer.setAlpha(s);
        float scale = 1.04f - 0.04f * s;
        sheetLayer.setScaleX(scale);
        sheetLayer.setScaleY(scale);
    }

    /**
     * While the drawer slides, the focus in the drawer, the hero and the capsule jumps instead of animating: the shelf's
     * focus alone is cheap over the sliding sky (10 ms a frame on a Realtek TCL), but a redraw of the drawer's cards or
     * of the hero on top of it took 35 to 45 ms of GPU there (most frames dropped when a key came during the slide).
     */
    private void settleWhileSliding() {
        if (drawer.settled()) return;
        if (settle(drawerFocus)) drawerDirty = true;
        if (settle(cardFocus) | settle(topFocus)) heroDirty = statusDirty = true;
        if (settle(statusFocus)) statusDirty = true;
        if (!heroFocus.settled()) {
            heroFocus.snap(heroFocus.target);
            heroDirty = true;
        }
    }

    private static boolean settle(Spring[] springs) {
        boolean moved = false;
        for (Spring s : springs) {
            if (s.settled()) continue;
            s.snap(s.target);
            moved = true;
        }
        return moved;
    }

    private static void show(View v, float alpha, float translationY) {
        v.setAlpha(alpha);
        v.setTranslationY(translationY);
        v.setVisibility(alpha > 0.002f ? VISIBLE : INVISIBLE);
    }

    private void updateSleep() {
        boolean here = Prefs.sleepShown() && !android.provider.Settings.canDrawOverlays(getContext());   // else SleepOverlay
        int left = here ? SleepTimer.minutesLeft(getContext()) : 0;
        String text = left == 0 ? "" : Ui.trf("Off in {time}", "time", SleepTimer.duration(left));
        if (text.equals(sleepText)) return;
        sleepText = text;
        statusDirty = true;
    }

    private boolean updateClock() {
        long now = System.currentTimeMillis();
        long minute = now / 60_000;
        if (minute == clockMinute || clockPaint == null) return false;
        clockMinute = minute;
        clockText = Ui.clock(now);
        // This fork: with the year, and capitalized ("Terça-feira, 1 de dezembro de 2026").
        String date = Ui.datePattern("format|EEEE, MMMM d, yyyy").format(now);
        dateText = date.isEmpty() ? date : date.substring(0, 1).toUpperCase(Ui.locale()) + date.substring(1);
        greeting = greeting(now);
        birthday = Birthdays.line(now);
        return true;
    }

    /** 5 to 12 morning, 12 to 19 afternoon, 19 to midnight evening, midnight to 5 "madrugada". */
    private static String greeting(long now) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(now);
        int h = c.get(java.util.Calendar.HOUR_OF_DAY);
        return h < 5 ? Ui.tr("greeting|Good small hours") : h < 12 ? Ui.tr("greeting|Good morning")
                : h < 19 ? Ui.tr("greeting|Good afternoon") : Ui.tr("greeting|Good evening");
    }

    private void updatePalette() {
        HomeData.Weather wx = data.weather;
        Shaders.sky(scene.palette, System.currentTimeMillis(), wx.sunrise, wx.sunset);
        scene.applyPalette();
    }

    // MARK: - Recommendations: hero and background

    private Recs.Pick currentPick() {
        return picks.isEmpty() ? null : picks.get(Math.min(pickIndex, picks.size() - 1));
    }

    /** This hour's picks: the cards and the background image (called when Recs notifies and every 15 s). */
    private void updatePicks() {
        if (labelPaint == null) return;
        updateCards();
    }

    private static boolean samePicks(List<Recs.Pick> a, List<Recs.Pick> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!Recs.key(a.get(i)).equals(Recs.key(b.get(i)))) return false;
        return true;
    }

    /**
     * Rebuilds the hero. With `animate`, a different title slides in while the previous one slides out; details that
     * arrive later (genre, runtime) just appear.
     */
    private void refreshHero(boolean animate) {
        Hero next = makeHero();
        if (next.sameText(hero) && hero.dots == next.dots && hero.dot == next.dot && hero.button == next.button) return;
        boolean other = hero != null && (hero.clock != next.clock || !hero.title.equals(next.title));
        if (animate && other) {
            heroFrom = hero;
            heroFadeAt = SystemClock.uptimeMillis();
        }
        boolean layoutChanged = hero == null || hero.clock != next.clock;
        hero = next;
        heroDirty = true;
        if (layoutChanged) layoutStatus();
    }

    private Hero makeHero() {
        Hero h = new Hero();
        Recs.Pick p = currentPick();
        if (p == null) {
            h.clock = true;
            h.label = Ui.date(System.currentTimeMillis()).toUpperCase(Ui.locale());
            return h;
        }
        h.label = Recs.periodLabel();
        h.title = p.title == null ? "" : p.title;
        h.meta = p.meta == null ? "" : p.meta;
        h.button = p.pkg != null;
        h.dots = picks.size();
        h.dot = pickIndex;
        h.titleLayout = StaticLayout.Builder.obtain(h.title, 0, h.title.length(), titlePaint, Math.max(1, Math.round(HERO_TITLE_W * k)))
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setLineSpacing(0, 0.94f)
                .setIncludePad(false)
                .build();
        return h;
    }

    /** ←/→ on the hero: the next (or previous) of this hour's picks. */
    private boolean browse(int dir) {
        if (picks.size() < 2) return false;
        int next = pickIndex;
        for (int i = 0; i < picks.size(); i++) {
            next = (next + dir + picks.size()) % picks.size();
            if (zone != Z_HERO || picks.get(next).pkg != null) break;
        }
        if (next == pickIndex) return false;
        pickIndex = next;
        heroSlide = dir;
        refreshHero(true);
        Backdrop b = recs.backdrop(currentPick());
        if (b != null) showBackdrop(b);
        spoken.focusMoved();
        return true;
    }

    /** Swaps the background with a cross-fade (from one image to another, from the gradient to an image, or back). */
    private void showBackdrop(Backdrop b) {
        if (b == bgTo) return;
        long up = SystemClock.uptimeMillis();
        // In the middle of another swap, start from whichever is more visible.
        if (bgFadeAt == 0 || fadeEase(bgFadeAt, up) >= 0.5f) bgFrom = bgTo;
        bgTo = b;
        bgFadeAt = up;
        nightPair = false;
        if (b == null || glassOf(b) == null) return;
        if (bgFrom == null || glassOf(bgFrom) == null) {
            scene.setFrost(frostOf(b));
            scene.setGlassImage(glassOf(b));
        } else {
            scene.setGlassImages(glassOf(bgFrom), glassOf(b));
        }
    }

    /** What the glass shows: the photo lightened (by day), darkened (at night) or blended in between. */
    private int[] glassOf(Backdrop b) {
        if (b.nightGlass == null || night <= 0.001f) return b.lightGlass;
        if (night >= 0.999f) return b.nightGlass;
        // During the transition, the blend (only for the current background; a photo fading in uses the nearer side).
        if (b != bgTo) return night < 0.5f ? b.lightGlass : b.nightGlass;
        for (int i = 0; i < glassNight.length; i++) glassNight[i] = mix(b.lightGlass[i], b.nightGlass[i], night);
        return glassNight;
    }

    /**
     * No photo: the glass reads the background's own colour (not Scene's default aurora, which isn't on screen): the
     * gray, or in Continue Watching the focused card's tint.
     */
    private void neutralGlass() {
        if (!scene.shaded()) {   // Android 8 to 12: a gray image would be one more full-area pass for the flat look
            scene.clearFrost();
            scene.clearGlass();
            nightPair = false;
            glassEasing = false;
            return;
        }
        plainImage(neutralFrostPx, Backdrop.FW, Backdrop.FH, tintTo);
        plainImage(neutralGlassPx, Backdrop.GW, Backdrop.GH, tintTo);
        scene.setFrost(neutralFrostPx);
        scene.setGlassImage(neutralGlassPx);
        nightPair = false;
        glassEasing = false;
    }

    /** The plain background (no photo) as an image for the glass, row by row (`card`: the tint's colour). */
    private void plainImage(int[] px, int width, int height, int card) {
        for (int j = 0; j < height; j++) {
            java.util.Arrays.fill(px, j * width, (j + 1) * width, plainAt((j + 0.5f) / height, card));
        }
    }

    /** The plain background's colour at height y (0 = top, 1 = bottom), as drawLightSky draws it. */
    private int plainAt(float y, int card) {
        if (!continueMode()) return blend(blend(DAY_TOP, DAY_BOTTOM, y), blend(NIGHT_TOP, NIGHT_BOTTOM, y), night);
        return blend(tintColor(card), 0xFF000000, 0.2f * y);   // under drawTint's shade
    }

    /** The card's colour as a pale tint by day, a deep one at night (drawTint, before its shade). */
    private int tintColor(int card) {
        return blend(blend(0xFFEEEFF3, card, 0.34f), blend(0xFF141416, card, 0.3f), night);
    }

    /** The day glass's colour: white, or in Continue Watching white with a little of the background's tint. */
    private int glassLight() {
        if (!continueMode()) return blend(0xFFFFFFFF, DAY_TOP, 0.55f);   // this fork: the sky's blue in the glass
        return blend(0xFFFFFFFF, blend(tintFrom, tintTo, Ui.clamp(tintMix.value)), 0.18f);
    }

    /** What the frosted glass shows (drawer, toasts): the blurred photo, darkened at night. */
    private int[] frostOf(Backdrop b) {
        if (b.nightFrost == null || night <= 0.001f) return b.frost;
        if (night >= 0.999f) return b.nightFrost;
        if (b != bgTo) return night < 0.5f ? b.frost : b.nightFrost;
        for (int i = 0; i < frostNight.length; i++) frostNight[i] = mix(b.frost[i], b.nightFrost[i], night);
        return frostNight;
    }

    // MARK: - Night look

    /** Day or night right now (from the sun at your location); `animate`: with the transition. */
    private void checkNight(boolean animate) {
        boolean want = data.isNight(System.currentTimeMillis());
        if (want == nightTarget) return;
        nightTarget = want;
        if (animate && running) {
            nightFrom = night;
            nightAt = SystemClock.uptimeMillis();
        } else {
            night = want ? 1 : 0;
            nightAt = 0;
            nightChanged();
        }
    }

    /** Advances the day ⇄ night transition; true while it runs. */
    private boolean tickNight(long up) {
        if (nightAt == 0) return false;
        float t = Ui.clamp((up - nightAt) / NIGHT_MS), to = nightTarget ? 1 : 0;
        night = nightFrom + (to - nightFrom) * t * t * (3 - 2 * t);
        if (t >= 1) {
            night = to;
            nightAt = 0;
        }
        nightChanged();
        return true;
    }

    /** Redraws for the current night value (the glass now reads the lightened, blended or darkened photo). */
    private void nightChanged() {
        if (bgFadeAt == 0 && bgTo != null && bgTo.lightGlass != null) {
            scene.setFrost(frostOf(bgTo));
            if (nightAt != 0 && bgTo.nightGlass != null) {
                if (!nightPair) {
                    scene.setGlassImages(bgTo.lightGlass, bgTo.nightGlass);
                    nightPair = true;
                }
                scene.setGlassMix(night);
            } else {
                scene.setGlassImage(glassOf(bgTo));
                nightPair = false;
            }
        } else if (bgFadeAt == 0 && bgTo == null) {
            neutralGlass();
        }
        heroDirty = statusDirty = tilesDirty = drawerDirty = true;
        sky.invalidate();
        platter.invalidate();
    }

    /** How dark it is: 0 = day, 1 = night (in between during the transition). */
    private float dark() {
        return night;
    }

    /** The day color or the night color, depending on the night value (blended during the transition). */
    private int tone(int onLight, int onDark) {
        return blend(onLight, onDark, dark());
    }

    private float tone(float onLight, float onDark) {
        return onLight + (onDark - onLight) * dark();
    }

    /** Text colors for the current night value (dark by day, white at night). */
    private void applyTone() {
        lTitle.setColor(tone(L_INK, WHITE));
        lTab.setColor(tone(L_DIM, 0xFF8E8E93));
        lTabOn.setColor(tone(L_INK, WHITE));
        lCardTitle.setColor(tone(L_INK, WHITE));
        lCardMeta.setColor(tone(L_DIM, 0xFF98989D));
        lQuote.setColor(tone(L_FAINT, 0xB8FFFFFF));
        lTip.setColor(tone(L_INK, WHITE));
        lDate.setColor(tone(L_DIM, 0xFF98989D));
        lClock.setColor(tone(L_INK, WHITE));
        lWeather.setColor(tone(L_DIM, 0xFF98989D));
        lClockQuote.setColor(tone(L_DIM, 0xFF98989D));
        staleQuote.setColor(tone(L_FAINT, 0x99FFFFFF));
        if (continueMode()) applyWatchContrast();
    }

    private int watchTextBg, watchQuoteBg, watchTitleInk, watchMetaInk, watchQuoteInk;
    private int watchTitleColor, watchMetaColor, watchQuoteColor;
    private boolean watchColorsReady;

    /** Contrast changes only with the background or the day/night text colours. */
    private void applyWatchContrast() {
        int card = blend(tintFrom, tintTo, Ui.clamp(tintMix.value));
        int behind = plainAt((L_CARDS_TOP + WatchArt.H + 70) * k / Math.max(1, h), card);
        int quoteBg = plainAt((L_TABBAR_TOP + L_TABBAR_H / 2) * k / Math.max(1, h), card);
        int title = lCardTitle.getColor(), meta = lCardMeta.getColor(), quote = lQuote.getColor();
        if (!watchColorsReady || behind != watchTextBg || quoteBg != watchQuoteBg
                || title != watchTitleInk || meta != watchMetaInk || quote != watchQuoteInk) {
            watchTextBg = behind;
            watchQuoteBg = quoteBg;
            watchTitleInk = title;
            watchMetaInk = meta;
            watchQuoteInk = quote;
            watchTitleColor = readable(title, behind);
            watchMetaColor = readable(meta, behind);
            watchQuoteColor = readable(quote, quoteBg);
            watchColorsReady = true;
        }
        lCardTitle.setColor(watchTitleColor);
        lCardMeta.setColor(watchMetaColor);
        lQuote.setColor(watchQuoteColor);
    }

    private boolean tickBackgroundFade(long up) {
        if (bgFadeAt == 0) return false;
        float e = fadeEase(bgFadeAt, up);
        if (bgTo != null && bgFrom != null && glassOf(bgFrom) != null && glassOf(bgTo) != null) {
            if (drawerLayer.getVisibility() == VISIBLE || toast != null) {
                int[] from = frostOf(bgFrom), to = frostOf(bgTo);
                for (int i = 0; i < frostMix.length; i++) frostMix[i] = mix(from[i], to[i], e);
                scene.setFrost(frostMix);
            }
            scene.setGlassMix(e);
        }
        if (e >= 1) {
            bgFadeAt = 0;
            bgFrom = null;
            if (bgTo == null) {
                neutralGlass();
            } else {
                scene.setFrost(frostOf(bgTo));
                if (glassOf(bgTo) != null) scene.setGlassImage(glassOf(bgTo));
            }
        }
        return true;
    }

    private boolean tickHeroFade(long up) {
        if (heroFadeAt == 0) return false;
        if (fadeEase(heroFadeAt, up) >= 1) {
            heroFadeAt = 0;
            heroFrom = null;
        }
        return true;
    }

    private float fadeEase(long start, long up) {
        return fadeEase(start, up, FADE_MS);
    }

    private static float fadeEase(long start, long up, float duration) {
        float t = Ui.clamp((up - start) / duration);
        return t * t * (3 - 2 * t);
    }

    private static int mix(int a, int b, float f) {
        int r = Math.round(((a >> 16) & 255) * (1 - f) + ((b >> 16) & 255) * f);
        int g = Math.round(((a >> 8) & 255) * (1 - f) + ((b >> 8) & 255) * f);
        int bl = Math.round((a & 255) * (1 - f) + (b & 255) * f);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    // MARK: - Background

    private void drawSky(Canvas c) {
        drawLightSky(c);
    }

    /** Blends a color on top (the drawer's veil) as part of drawing the image, without another layer. */
    private android.graphics.ColorFilter veil(float amount, int color) {
        if (amount <= 0.002f) return null;
        amount = Math.round(amount * 255) / 255f;
        if (amount == veilAmount && color == veilColor) return veilFilter;
        veilAmount = amount;
        veilColor = color;
        float keep = 1 - amount;
        return veilFilter = new android.graphics.ColorMatrixColorFilter(new float[] {
            keep, 0, 0, 0, ((color >> 16) & 255) * amount,
            0, keep, 0, 0, ((color >> 8) & 255) * amount,
            0, 0, keep, 0, (color & 255) * amount,
            0, 0, 0, 1, 0});
    }

    private void drawImage(Canvas c, Bitmap image, float alpha) {
        if (image == null || alpha <= 0.004f) return;
        imagePaint.setAlpha(Math.round(255 * Math.min(1, alpha)));
        c.drawBitmap(image, null, screen, imagePaint);
    }

    // MARK: - Hero

    private static void text(Canvas c, String s, float x, float y, Paint p, int color, float alpha) {
        if (s == null || s.isEmpty()) return;
        p.setColor(Ui.alpha(color, alpha));
        c.drawText(s, x, y, p);
    }

    // MARK: - Corner capsule: time and weather (when the hero shows a recommendation) and icon-only buttons

    /** Live TV, the inputs with a device on, All Apps and Settings. */
    private static List<HomeApps.Item> statusList(Context c) {
        List<HomeApps.Item> list = new ArrayList<>();
        list.addAll(HomeApps.shortcuts(c));
        list.add(HomeApps.settings());
        return list;
    }

    private void setStatusItems(List<HomeApps.Item> list) {
        boolean same = list.size() == statusItems.size();
        for (int i = 0; same && i < list.size(); i++) same = list.get(i).key.equals(statusItems.get(i).key);
        String focusedKey = statusIndex < statusItems.size() ? statusItems.get(statusIndex).key : null;
        statusItems = list;
        if (!same || statusFocus.length != list.size()) {
            statusFocus = new Spring[list.size()];
            statusRects = new RectF[list.size()];
            int index = Math.min(statusIndex, Math.max(0, list.size() - 1));
            for (int i = 0; i < statusFocus.length; i++) {
                statusFocus[i] = new Spring(0.26f, 0.85f, 0);
                statusRects[i] = new RectF();
                if (list.get(i).key.equals(focusedKey)) index = i;   // a device came on: keep focus on the same button
            }
            statusIndex = index;
            if (zone == Z_STATUS && list.isEmpty()) zone = Z_SHELF;
            aim(statusFocus, zone == Z_STATUS ? statusIndex : -1, true);   // only the capsule's springs
            statusDirty = true;
        }
        layoutStatus();
    }

    private boolean showInfo() {
        return hero != null && !hero.clock;
    }

    private void layoutStatus() {
        if (capsuleText == null) return;
        int n = statusItems.size();
        float b = BUTTON * k, gap = 4 * k, pad = 6 * k;
        float info = 0;
        if (showInfo()) {
            info = 26 * k + capsuleText.measureText(clockText);
            HomeData.Weather wx = data.weather;
            if (!Double.isNaN(wx.temp) && Prefs.weather()) {
                info += 22 * k + Symbols.width(getContext(), Symbols.weather(wx.code, wx.isDay), 24 * k) + 8 * k
                        + capsuleText.measureText(HomeData.degrees(wx.temp));
            }
            info += 22 * k;
        }
        capsuleInfoW = info;
        float buttons = n * b + Math.max(0, n - 1) * gap;
        float right = CONTENT_R * k, top = CAPSULE_TOP * k;
        float left = right - pad - buttons - (info > 0 ? info + 12 * k : pad);
        capsuleRect.set(left, top, right, top + CAPSULE_H * k);
        float x = right - pad - buttons, cy = capsuleRect.centerY();
        for (int i = 0; i < n; i++) {
            statusRects[i].set(x, cy - b / 2, x + b, cy + b / 2);
            x += b + gap;
        }
        statusDirty = true;
    }

    // MARK: - Quotes and shelf

    /** "Last opened first": the app just left comes first, focused, before the screen shows (no file or package reads). */
    private void reorderRecent() {
        int v = Recent.version;
        if (v == recentVersion || reordering || pendingOrderSaves > 0) return;   // a move being saved goes first
        recentVersion = v;
        showRecent(Recent.orderKnown(shelf));
    }

    /** The shelf in this order, focused on its first app (nothing changes when it's already so). */
    private void showRecent(List<HomeApps.Item> ordered) {
        boolean same = true;
        for (int i = 0; same && i < ordered.size(); i++) same = ordered.get(i) == shelf.get(i);
        if (same) return;
        shelfIndex = 0;
        shelfFirst = 0;
        setShelf(ordered);
    }

    private void setShelf(List<HomeApps.Item> list) {
        wake();
        cancelReorder(true);    // the list changed under the move (an app installed or removed)
        tileShaders = new LinearGradient[0];
        boolean same = list.size() == shelf.size();
        for (int i = 0; same && i < list.size(); i++) same = list.get(i).key.equals(shelf.get(i).key);
        shelf = list;
        if (!same || tileFocus.length != list.size()) {
            tileFocus = new Spring[list.size()];
            tileSlide = new Spring[list.size()];
            tileRects = new RectF[list.size()];
            for (int i = 0; i < tileFocus.length; i++) {
                tileFocus[i] = new Spring(0.34f, 0.74f, 0);
                tileSlide[i] = new Spring(0.32f, 0.86f, 0);
                tileRects[i] = new RectF();
            }
            shelfIndex = Math.min(shelfIndex, Math.max(0, list.size() - 1));
            retarget(true);
            layoutShelf();
        }
        tilesDirty = true;
        platter.invalidate();
    }

    private void layoutShelf() {
        int n = Math.min(shelf.size(), shelfVisible);
        float pad = SHELF_PAD * k, gap = TILE_GAP * k;
        float full = (CONTENT_R - MARGIN) * k;
        // Tiles in the TV banners' own 16:9, so an app's art is never stretched; never taller than L_TILE_H. The glass
        // keeps its bottom edge, so with more apps it only gets lower.
        float tw = Math.min(L_TILE_H * 16f / 9 * k, (full - Math.max(0, n - 1) * gap) / Math.max(1, n));
        float th = tw * 9f / 16;
        float width = n * tw + Math.max(0, n - 1) * gap, left = (w - width) / 2f;
        float top = (L_PLATTER_TOP + L_TILE_H) * k - th;
        platterRect.set(left - pad, top, left + width + pad, top + th + 2 * pad);
        snap(platterRect);
        shelfFirst = Math.max(0, Math.min(shelfFirst, shelf.size() - n));
        float x = left - shelfFirst * (tw + gap), y = top + pad;
        for (int i = 0; i < shelf.size(); i++) {
            tileRects[i].set(x, y, x + tw, y + th);
            snap(tileRects[i]);
            x += tw + gap;
        }
        crispLogos.clear();
    }

    /** Scrolls the shelf, one app at a time, so the focused app is shown: the tiles slide there (unless `snap`). */
    private void revealShelf(boolean snap) {
        int n = Math.min(shelf.size(), shelfVisible);
        int first = Math.max(0, Math.min(Math.max(shelfFirst, shelfIndex - n + 1), Math.min(shelfIndex, shelf.size() - n)));
        if (first == shelfFirst || tileRects.length == 0) return;
        float dx = (shelfFirst - first) * (tileRects[0].width() + TILE_GAP * k);
        for (int i = 0; i < tileRects.length; i++) {
            tileRects[i].offset(dx, 0);
            if (!snap && i < tileSlide.length) tileSlide[i].value -= dx;
        }
        shelfFirst = first;
        tilesDirty = true;
        if (snap) return;
        reorderAnim = true;   // the same slides as moving an app
        wake();
    }

    /** Shelf layer: the glass bar and its shadow (it only changes with the background). */
    private void drawPlatter(Canvas c) {
        if (shelf.isEmpty()) return;
        float radius = (TILE_RADIUS + SHELF_PAD) * k;
        tmp.set(platterRect);
        tmp.offset(0, 18 * k);
        shadow.setColor(tone(0x1F000000, 0x52000000));
        shadows.draw(c, tmp, radius, SHADOW_BLUR * k, shadow);
        // White glass by day; smoked glass at night.
        scene.liquid(c, platterRect, radius, tone(glassLight(), SMOKE), tone(0.42f, 0.12f), tone(0.03f, 0.08f),
                tone(30, 34) * k, tone(22, 28) * k, tone(0.65f, 0.95f), 1);
    }

    /** The quotes row's text and sizes, for one set of coins, prices and text size. */
    private final class Quotes {
        final int[] coins;
        final double[] prices;
        final float size, cap, halfCap;
        final String[] values;
        final float[] glyphs, widths;

        Quotes(int[] coins, double[] all, Paint text) {
            this.coins = coins;
            size = text.getTextSize();
            cap = Ui.cap(text);
            halfCap = Ui.halfCap(text);
            int n = coins.length;
            prices = new double[n];
            values = new String[n];
            glyphs = new float[n];
            widths = new float[n];
            for (int i = 0; i < n; i++) {
                prices[i] = all[coins[i]];
                values[i] = HomeData.compact(prices[i]);
                glyphs[i] = Glyphs.width(getContext(), HomeData.COINS[coins[i]], cap);
                widths[i] = text.measureText(values[i]);
            }
        }

        boolean matches(int[] now, double[] all, float textSize) {
            if (now != coins || textSize != size) return false;
            for (int i = 0; i < coins.length; i++) if (Double.compare(all[coins[i]], prices[i]) != 0) return false;
            return true;
        }
    }

    private Quotes quotes;
    // What's playing, cut to fit the tab row and the clock's row: once per title, never while drawing.
    private String playingTab, playingClock;
    private float playingTabWidth, playingTabCap, playingClockCap;
    private final RectF barRect = new RectF();
    // The bars bounce for a few seconds when the title changes, then stand still: bouncing all along redrew the top
    // layer 10 times a second (~8% of a core on a Skyworth's Cortex-A55), the still screen nothing.
    private static final long BAR_FRAME_MS = 100, BARS_BOUNCE_MS = 3000;
    private long barsUntil;
    private String shownTitle;   // kept while the screen is hidden: showing it again with the same title is no change
    private final Runnable bars = new Runnable() {
        @Override public void run() {
            if (!running || playingTab == null) return;
            heroDirty = true;
            wake();
            if (SystemClock.uptimeMillis() < barsUntil) handler.postDelayed(this, BAR_FRAME_MS);
        }
    };

    private void bounceBars() {
        handler.removeCallbacks(bars);
        if (playingTab == null) return;
        barsUntil = SystemClock.uptimeMillis() + BARS_BOUNCE_MS;
        handler.post(bars);
    }

    /** What's playing changed (or stopped). */
    private void onPlaying() {
        fitPlaying();
        heroDirty = true;
        wake();
        // Only a new title bounces the bars and is said to TalkBack: not a subtitle some players rewrite every second (the
        // time), and not the same title again when the screen shows.
        String title = playing.title, now = playing.text;
        if (title != null && now != null && running && playingTab != null && !title.equals(shownTitle)) {
            shownTitle = title;
            bounceBars();
            if (readerOn()) announceForAccessibility(Ui.trf("Now playing: {what}", "what", now.replace(" · ", ", ")));
        }
    }

    /**
     * A screen reader is on (TalkBack, or another service that speaks): only then is a new title announced. Other
     * accessibility services (a button mapper, a sleep timer) would get the announcement too, for nothing.
     */
    private boolean readerOn() {
        AccessibilityManager am = getContext().getSystemService(AccessibilityManager.class);
        return am != null && am.isEnabled()
                && !am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN).isEmpty();
    }

    private void fitPlaying() {
        String now = playing.text;
        if (now == null || lQuote == null) {
            playingTab = playingClock = null;
            return;
        }
        fitPaint.set(lQuote);
        playingTab = TextUtils.ellipsize(now, fitPaint, 640 * k, TextUtils.TruncateAt.END).toString();
        playingTabWidth = lQuote.measureText(playingTab);
        playingTabCap = Ui.cap(lQuote);
        playingClockCap = Ui.cap(lClockQuote);
        fitPaint.set(lClockQuote);
        playingClock = TextUtils.ellipsize(now, fitPaint, (G_LEFT - 24 - MARGIN - 60) * k, TextUtils.TruncateAt.END).toString();
    }

    /** Coin logo + price in the configured currency, in a row at the right end of the tab bar. */
    private void drawQuotes(Canvas c) {
        boolean clock = clockMode();
        // At the right margin, under the round buttons: the shelf's glass is narrower and centred with few apps.
        float right = CONTENT_R * k;
        applyTone();
        Paint text = clock ? lClockQuote : lQuote;
        // The corner buttons' names appear in this row: the quotes fade out while one of them has focus.
        float fade = 1;
        for (int i = TABS; i < TABS + lightButtons.size() && !clock; i++) fade = Math.min(fade, 1 - Ui.clamp(topFocus[i].value));
        if (fade <= 0.01f) return;
        int textColor = text.getColor();
        text.setColor(Ui.alpha(textColor, fade));
        // What an app is playing takes the quotes' place while it plays.
        String line = clock ? playingClock : playingTab;
        if (line != null) {
            float cap = clock ? playingClockCap : playingTabCap, gap = cap * 0.6f;
            float base = clock ? (L_QUOTES_BASE + (weatherTwoLines ? 46 : 0)) * k : (L_TABBAR_TOP + L_TABBAR_H / 2) * k + cap / 2;
            float x = clock ? MARGIN * k : right - playingTabWidth - gap - NowPlaying.barsWidth(cap);
            NowPlaying.drawBars(c, x, base, cap, text, SystemClock.uptimeMillis() < barsUntil, barRect);
            c.drawText(line, x + NowPlaying.barsWidth(cap) + gap, base, text);
            text.setColor(textColor);
            return;
        }
        // One read of the list, so n always matches the coins drawn below.
        int[] coins = HomeData.active();
        int n = coins.length;
        if (n == 0) { text.setColor(textColor); return; }
        // Measured once per set of prices: this row is redrawn on every frame of the cards' focus animation, and
        // measuring text there cost ~3 ms a frame on a Mi Box 3.
        Quotes q = quotes;
        if (q == null || !q.matches(coins, data.prices, text.getTextSize())) {
            q = quotes = new Quotes(coins, data.prices, text);
        }
        // On the tab row, at the right.
        float base = clock ? (L_QUOTES_BASE + (weatherTwoLines ? 46 : 0)) * k : (L_TABBAR_TOP + L_TABBAR_H / 2) * k + q.halfCap;
        float cap = q.cap, gap = (clock ? 8 : 6) * k, spacing = (clock ? 32 : 24) * k;
        float total = spacing * (n - 1);
        for (int i = 0; i < n; i++) total += q.glyphs[i] + gap + q.widths[i];
        float x = clock ? MARGIN * k : right - total;
        int coinColor = clock ? text.getColor() : Ui.alpha(tone(0xB38E8E93, 0x8CFFFFFF), fade);
        for (int i = 0; i < n; i++) {
            Glyphs.coin(getContext(), c, HomeData.COINS[coins[i]], x + q.glyphs[i] / 2, base - cap / 2, cap, coinColor);
            x += q.glyphs[i] + gap;
            c.drawText(q.values[i], x, base, text);
            x += q.widths[i] + spacing;
        }
        text.setColor(textColor);
        String stale = HomeData.staleness(data.pricesAt, 5 * 60_000L);
        if (stale.isEmpty()) return;
        if (clock) c.drawText(stale, x - spacing + 24 * k + staleQuote.measureText(stale), base, staleQuote);
        else c.drawText(stale, right - total - 24 * k, base, staleQuote);
    }

    private void drawTiles(Canvas c) {
        // The focused one last: it grows over its neighbors without being covered by them.
        int top = -1;
        float most = 0.02f;
        for (int i = 0; i < shelf.size(); i++) {
            if (tileFocus[i].value > most) {
                most = tileFocus[i].value;
                top = i;
            }
        }
        if (!reorderTop && liftIndex >= 0 && liftIndex < shelf.size() && moveLift.value > 0.02f) top = liftIndex;
        int last = Math.min(shelf.size(), shelfFirst + shelfVisible);
        // Scrolling, tiles slide in and out through the glass's sides (only those that show any part are drawn). Only
        // then: on a shelf that fits, the clip would cut the end tiles' shadows in a straight line.
        boolean scrolls = shelf.size() > shelfVisible;
        if (scrolls) {
            c.save();
            c.clipRect(platterRect.left, 0, platterRect.right, h);
        }
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < shelf.size(); i++) {
                if ((pass == 0) == (i == top)) continue;
                float slid = i < tileSlide.length ? tileSlide[i].value : 0;
                if (tileRects[i].right + slid <= platterRect.left || tileRects[i].left + slid >= platterRect.right) continue;
                // Moving apps: the tile slides from where it was and the lifted one wiggles (only then: no extra work
                // otherwise).
                float dx = i < tileSlide.length ? tileSlide[i].value : 0;
                float angle = !reorderTop && i == liftIndex ? wiggle * moveLift.value : 0;
                if (dx == 0 && angle == 0) {
                    drawShelfTile(c, i);
                    continue;
                }
                c.save();
                c.translate(dx, 0);
                c.rotate(angle, tileRects[i].centerX(), tileRects[i].centerY());
                drawShelfTile(c, i);
                c.restore();
            }
        }
        if (scrolls) c.restore();
        // More apps than fit: a small arrow inside the glass's edge on each side that has more, where no tile reaches
        // even focused (inside the screen's safe area).
        float cy = platterRect.centerY(), size = 28 * k, inset = 14 * k;
        int ink = tone(0x99000000, 0xCCFFFFFF);
        if (last < shelf.size()) Symbols.draw(getContext(), c, "chevron_right", platterRect.right - inset, cy, size, ink);
        if (shelfFirst > 0) {
            c.save();
            c.scale(-1, 1, platterRect.left + inset, cy);
            Symbols.draw(getContext(), c, "chevron_right", platterRect.left + inset, cy, size, ink);
            c.restore();
        }
    }

    /**
     * App icon like the ones in the tvOS 27 Dock: the brand color edge to edge (a soft gradient) with the logo.
     * Focused: it grows 20% from the center, with a deep shadow (it "rises" toward the viewer) and a subtle glow at the
     * top. No border and no reflection, as Apple does it.
     */
    private void drawShelfTile(Canvas c, int i) {
        HomeApps.Item it = shelf.get(i);
        // Lifted to be moved: a little bigger than focused, with a deeper shadow.
        float l = !reorderTop && i == liftIndex ? Math.max(0, moveLift.value) : 0;
        float f = tileFocus[i].value, fc = Ui.clamp(f), s = 1 + FOCUS_GROW * f + LIFT_GROW * l;
        RectF base = tileRects[i];
        float bw = base.width(), bh = base.height(), r0 = TILE_RADIUS * k;
        float cx = base.centerX(), cy = base.centerY();
        cell.set(cx - bw * s / 2, cy - bh * s / 2, cx + bw * s / 2, cy + bh * s / 2);
        float r = r0 * s;
        // Shadow at the resting icon size, enlarged by the transform (so the blur stays cached): short at rest, deep
        // and lower when focused.
        c.save();
        c.translate(cx, cy);
        c.scale(s, s);
        tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
        tmp.offset(0, (4 + 14 * f + 6 * l) * k);
        shadowDeep.setColor(Ui.alpha(0xFF000000, tone(0.14f, 0.3f) + tone(0.18f, 0.3f) * fc + 0.14f * Ui.clamp(l)));
        shadows.draw(c, tmp, r0, DEEP_BLUR * k, shadowDeep);
        c.restore();
        int[] style = TILE_STYLE.get(it.key);
        if (it.logo != null && style != null) {
            if (tileShaders.length != shelf.size() || tileShaderH != bh) {
                tileShaders = new LinearGradient[shelf.size()];
                tileShaderH = bh;
                tileGlow = new LinearGradient(0, -bh / 2, 0, 0, 0x14FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
            }
            if (tileShaders[i] == null) {
                tileShaders[i] = new LinearGradient(0, -bh / 2, 0, bh / 2, style[0], style[1], Shader.TileMode.CLAMP);
            }
            c.save();
            c.translate(cx, cy);
            c.scale(s, s);
            tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
            tileFill.setShader(tileShaders[i]);
            tileFill.setAlpha(255);
            c.drawRoundRect(tmp, r0, r0, tileFill);
            if (fc > 0.01f) {
                tileFill.setShader(tileGlow);
                tileFill.setAlpha(Math.round(255 * fc));
                c.drawRoundRect(tmp, r0, r0, tileFill);
                tileFill.setAlpha(255);
            }
            tileFill.setShader(null);
            c.restore();
            drawLogo(c, it, cell, s, style[2]);
        } else if (it.logo != null) {
            tileFill.setShader(null);
            tileFill.setColor(0xFF161618);
            c.drawRoundRect(cell, r, r, tileFill);
            drawLogo(c, it, cell, s, 0);
        } else {
            if (it.tile != null) roundImage(c, it.tile, it.tileShader, cell, r);
        }
    }

    /**
     * `image` stretched over `cell`, with corners of radius `r`: the shader of an anti-aliased rounded rectangle. A
     * clipPath there isn't anti-aliased on some GPUs (stair-stepped corners on a MediaTek TV), and on Android 8 to 11 it
     * cost a mask on every frame of a focus animation (measured on a Mi Box 3: most of a 49 ms frame). `shader` is the
     * image's own, made with it (HomeApps.Item, Backdrop) and dropped with it; the canvas does the scaling, so drawing
     * changes nothing in it and allocates nothing.
     */
    private void roundImage(Canvas c, Bitmap image, BitmapShader shader, RectF cell, float r) {
        float sx = cell.width() / image.getWidth(), sy = cell.height() / image.getHeight();
        c.save();
        c.translate(cell.left, cell.top);
        c.scale(sx, sy);
        imageFill.setShader(shader);
        c.drawRoundRect(0, 0, image.getWidth(), image.getHeight(), r / sx, r / sy, imageFill);
        imageFill.setShader(null);
        c.restore();
    }

    /** The image cropped at the center to the cell's shape (not stretched), at `alpha`. */
    private void coverImage(Canvas c, Bitmap image, BitmapShader shader, RectF cell, float r, float alpha) {
        float iw = image.getWidth(), ih = image.getHeight();
        float sw = Math.min(iw, cell.width() / cell.height() * ih), sl = (iw - sw) / 2;
        float sx = cell.width() / sw, sy = cell.height() / ih;
        c.save();
        c.translate(cell.left, cell.top);
        c.scale(sx, sy);
        c.translate(-sl, 0);
        imageFill.setShader(shader);
        imageFill.setAlpha(Math.round(255 * alpha));
        c.drawRoundRect(sl, 0, sl + sw, ih, r / sx, r / sy, imageFill);
        imageFill.setAlpha(255);
        imageFill.setShader(null);
        c.restore();
    }

    /**
     * Logo at its "optical" size (all with the same amount of ink, plus each one's own adjustment, never past 80% × 62%
     * of the tile), centered and already filtered down to the focused tile size and to the resting one: focused or at
     * rest it is drawn pixel for pixel, without resampling (on a 720p UI, shrinking at draw time made it look jagged).
     */
    private void drawLogo(Canvas c, HomeApps.Item it, RectF box, float s, int mode) {
        boolean rest = s < 1 + FOCUS_GROW / 2;
        Bitmap logo = crispLogo(it, mode == 2 && it.logoDark != null, rest);
        if (logo == null) return;
        float scale = rest ? s : s / (1 + FOCUS_GROW);
        float dw = logo.getWidth() * scale, dh = logo.getHeight() * scale;
        float left = box.centerX() - dw / 2, top = box.centerY() - dh / 2;
        if (rest ? Math.abs(scale - 1) < 0.002f : scale > 0.998f) {
            left = Math.round(left);
            top = Math.round(top);
        }
        tmp.set(left, top, left + dw, top + dh);
        bitmapPaint.setColorFilter(mode == 1 ? whiteLogo : null);
        c.drawBitmap(logo, null, tmp, bitmapPaint);
        bitmapPaint.setColorFilter(null);
    }

    private Bitmap crispLogo(HomeApps.Item it, boolean dark, boolean rest) {
        Bitmap src = dark ? it.logoDark : it.logo;
        if (tileRects.length == 0) return src;
        String key = it.key + "@" + System.identityHashCode(src) + "@" + Math.round(tileRects[0].width()) + (rest ? "@rest" : "");
        Bitmap cached = crispLogos.get(key);
        if (cached != null) return cached;
        float bw = tileRects[0].width() * (1 + FOCUS_GROW), bh = tileRects[0].height() * (1 + FOCUS_GROW);
        float lw = src.getWidth(), lh = src.getHeight();
        float scale = (float) Math.sqrt(bw * bh * 0.085f / (lw * lh * Math.max(0.08f, it.logoInk))) * it.logoScale;
        scale = Math.min(scale, Math.min(bw * 0.76f / lw, bh * 0.58f / lh));
        if (rest) scale /= 1 + FOCUS_GROW;
        Bitmap out = Ui.downscale(src, Math.round(lw * scale), Math.round(lh * scale));
        crispLogos.put(key, out);
        return out;
    }

    // MARK: - Bottom drawer

    private static List<HomeApps.Item> drawerList(Context c) {
        List<HomeApps.Item> list = HomeApps.orderedInputs(c);
        list.addAll(HomeApps.drawerShortcuts(c));
        list.addAll(HomeAssistant.items(c));   // empty unless configured and on in Home Settings
        return list;
    }

    private void setDrawerItems(List<HomeApps.Item> list) {
        int inputs = 0;
        while (inputs < list.size() && (list.get(inputs).kind == HomeApps.INPUT || list.get(inputs).kind == HomeApps.LIVE_TV)) inputs++;
        boolean same = list.size() == drawerItems.size();
        for (int i = 0; same && i < list.size(); i++) {
            same = list.get(i).key.equals(drawerItems.get(i).key) && list.get(i).connected == drawerItems.get(i).connected;
        }
        int home = inputs;
        while (home < list.size() && list.get(home).kind != HomeApps.HOME_ASSISTANT) home++;
        drawerItems = list;
        drawerInputs = inputs;
        drawerHome = home;
        if (drawerFocus.length != list.size()) {
            drawerFocus = new Spring[list.size()];
            drawerRects = new RectF[list.size()];
            for (int i = 0; i < drawerFocus.length; i++) {
                drawerFocus[i] = new Spring(0.28f, 0.85f, 0);
                drawerRects[i] = new RectF();
            }
            drawerIndex = Math.min(drawerIndex, Math.max(0, list.size() - 1));
            retarget(true);
        }
        layoutDrawer();
        if (!same) drawerDirty = true;
    }

    private void layoutDrawer() {
        int n = drawerItems.size();
        float left = MARGIN * k, right = CONTENT_R * k;
        float gap = 18 * k, groupGap = 56 * k;
        int groups = Math.max(1, (drawerInputs > 0 ? 1 : 0) + (drawerHome > drawerInputs ? 1 : 0) + (n > drawerHome ? 1 : 0));
        float tw = Math.min(230 * k, (right - left - Math.max(0, n - groups) * gap - (groups - 1) * groupGap) / Math.max(1, n));
        float x = left, top = ROW_TOP * k;
        for (int i = 0; i < n; i++) {
            if ((i == drawerInputs || i == drawerHome) && i > 0) x += groupGap - gap;
            drawerRects[i].set(x, top, x + tw, top + ROW_H * k);
            snap(drawerRects[i]);
            x += tw + gap;
        }
        float cardsTop = CARDS_TOP * k, split = left + (right - left) * 0.585f;
        boolean wx = Prefs.weather(), qt = Prefs.quotes() && HomeData.active().length > 0;
        // A card that is off gives its room to the other one.
        weatherCard.set(left, cardsTop, qt ? split - 16 * k : right, cardsTop + CARDS_H * k);
        quotesCard.set(wx ? split + 16 * k : left, cardsTop, right, cardsTop + CARDS_H * k);
        snap(weatherCard);
        snap(quotesCard);
        // The symbols at their sizes at rest and focused: drawing them never scales one.
        for (HomeApps.Item it : drawerItems) {
            Symbols.warm(getContext(), it.symbol, 34 * k);
            Symbols.warm(getContext(), it.symbol, 34 * k * 1.07f);
        }
        Symbols.warmWeather(getContext(), 52 * k);
        Symbols.warmWeather(getContext(), 30 * k);
        Symbols.warm(getContext(), "sunrise", 22 * k);
        Symbols.warm(getContext(), "sunset", 22 * k);
        drawerDirty = true;
    }

    private void openDrawer() {
        if (drawerItems.isEmpty()) return;
        drawerOpen = true;
        drawer.target = 1;
        zone = Z_DRAWER;
        drawerIndex = shelf.isEmpty() ? 0 : nearest(drawerRects, tileRects[shelfIndex].centerX());
        for (int i = 0; i < drawerFocus.length; i++) drawerFocus[i].snap(i == drawerIndex ? 1 : 0);
        drawerDirty = true;
        readHome();
    }

    private void closeDrawer() {
        drawerOpen = false;
        drawer.target = 0;
        zone = Z_SHELF;
        for (Spring f : drawerFocus) f.snap(0);   // the drawer goes away: its focus doesn't need to animate
        handler.removeCallbacks(homeTick);
        if (!shelf.isEmpty() && drawerIndex < drawerRects.length) shelfIndex = nearest(tileRects, drawerRects[drawerIndex].centerX());
    }

    // MARK: - Home Assistant tiles

    /** Reads the tiles' states now and every HomeAssistant.REFRESH_MS while the drawer is open. */
    private final Runnable homeTick = this::readHome;

    private void readHome() {
        handler.removeCallbacks(homeTick);
        if (!running || !drawerOpen || drawerHome >= drawerItems.size()) return;
        HomeAssistant.refresh(getContext(), this::homeChanged);
        handler.postDelayed(homeTick, HomeAssistant.REFRESH_MS);
    }

    /** A state or a name changed: the tiles are drawn again (and TalkBack reads the new state). */
    private void homeChanged() {
        // A cover shows once its class is read, and a garage door or a gate goes: then the tiles themselves change.
        List<HomeApps.Item> tiles = HomeAssistant.itemsNow(getContext());
        boolean same = tiles.size() == drawerItems.size() - drawerHome;
        for (int i = 0; same && i < tiles.size(); i++) same = tiles.get(i).key.equals(drawerItems.get(drawerHome + i).key);
        if (!same) {
            List<HomeApps.Item> list = new ArrayList<>(drawerItems.subList(0, drawerHome));
            list.addAll(tiles);
            setDrawerItems(list);
        }
        for (int i = drawerHome; i < drawerItems.size(); i++) {
            HomeApps.Item it = drawerItems.get(i);
            if (it.control != null) it.label = it.control.name;
        }
        drawerDirty = true;
        wake();
    }

    private void pressHome(HomeApps.Item it) {
        if (it.control == null) return;
        HomeAssistant.activate(getContext(), it.control, ok -> {
            if (!ok) showToast(Ui.tr("Couldn't reach Home Assistant."));
            homeChanged();
        });
        homeChanged();   // a light shows its new state at once
    }

    /** Color for the drawer's text and symbols: dark by day, white at night. */
    private int drawerInk(float alpha) {
        return Ui.alpha(tone(L_INK, 0xFFFFFFFF), alpha);
    }

    /** Glass for a drawer card or button: white by day, smoked at night (both during the transition). */
    private void drawerGlass(Canvas c, RectF r, float radius, float lightTint, int shadowColor, float drop) {
        float dk = dark();
        if (dk < 0.999f) {
            tmp.set(r);
            tmp.offset(0, drop);
            shadow.setColor(Ui.alpha(shadowColor, 1 - dk));
            shadows.draw(c, tmp, radius, SHADOW_BLUR * k, shadow);
            scene.glass(c, r, radius, glassLight(), lightTint, 0, 0, 0.02f, 1, 1 - dk);
        }
        if (dk > 0.001f) scene.glass(c, r, radius, SMOKE, 0.4f, 0, 0, 0.02f, 1, dk);
    }

    private void drawerCard(Canvas c, RectF r) {
        drawerGlass(c, r, 30 * k, 0.72f, 0x1A000000, 10 * k);
    }

    private void drawDrawer(Canvas c) {
        if (drawerItems.isEmpty()) return;
        rowTitle.setColor(tone(L_DIM, 0xB3FFFFFF));
        cardTitle.setColor(tone(L_DIM, 0xB3FFFFFF));
        cardText.setColor(drawerInk(0.95f));
        cardDim.setColor(tone(L_DIM, 0xADFFFFFF));
        cardDimRight.setColor(tone(L_FAINT, 0x99FFFFFF));
        bigTemp.setColor(drawerInk(1));
        hourPaint.setColor(tone(L_DIM, 0xADFFFFFF));
        hourTemp.setColor(drawerInk(0.95f));
        dayLow.setColor(tone(L_DIM, 0xADFFFFFF));
        pricePaint.setColor(drawerInk(0.95f));
        float titleBase = ROW_TITLE * k;
        if (drawerInputs > 0) c.drawText(Ui.tr("Inputs"), drawerRects[0].left + 4 * k, titleBase, rowTitle);
        if (drawerInputs < drawerHome) c.drawText(Ui.tr("Shortcuts"), drawerRects[drawerInputs].left + 4 * k, titleBase, rowTitle);
        if (drawerHome < drawerItems.size()) c.drawText("Home Assistant", drawerRects[drawerHome].left + 4 * k, titleBase, rowTitle);
        int top = -1;
        for (int i = 0; i < drawerItems.size(); i++) if (drawerFocus[i].value > 0.02f && (top < 0 || drawerFocus[i].value > drawerFocus[top].value)) top = i;
        for (int i = 0; i < drawerItems.size(); i++) if (i != top) drawDrawerTile(c, i);
        if (top >= 0) drawDrawerTile(c, top);
        if (Prefs.weather()) drawWeatherCard(c, weatherCard);
        if (Prefs.quotes() && HomeData.active().length > 0) drawQuotesCard(c, quotesCard);
    }

    /** Square drawer button: symbol and name; an input with no device is dimmed. Focused: white, with dark text. */
    private void drawDrawerTile(Canvas c, int i) {
        HomeApps.Item it = drawerItems.get(i);
        float f = Ui.clamp(drawerFocus[i].value), s = 1 + 0.07f * f;
        RectF base = drawerRects[i];
        float cx = base.centerX(), cy = base.centerY();
        cell.set(cx - base.width() * s / 2, cy - base.height() * s / 2, cx + base.width() * s / 2, cy + base.height() * s / 2);
        float r = 20 * k * s;
        if (f > 0.01f) {
            tmp.set(cell);
            tmp.offset(0, 12 * k * f);
            shadow.setColor(Ui.alpha(0xFF000000, 0.45f * f));
            shadows.draw(c, tmp, r, SHADOW_BLUR * k, shadow);
        }
        if (f < 0.99f) drawerGlass(c, cell, r, 0.7f, 0x14000000, 6 * k);
        if (f > 0.01f) {
            fill.setShader(null);
            fill.setColor(Ui.alpha(WHITE, f));
            c.drawRoundRect(cell, r, r, fill);
        }
        boolean off = it.kind == HomeApps.INPUT && !it.connected
                || it.kind == HomeApps.HOME_ASSISTANT && it.control != null && !it.control.on();
        int ink = blend(tone(off ? 0xFF8E8E93 : L_INK, off ? 0x6BFFFFFF : 0xF2FFFFFF), INK, f);
        Symbols.draw(getContext(), c, it.symbol, cx, cell.top + cell.height() * 0.4f, 34 * k * s, ink);
        drawerLabel.setColor(ink);
        drawerLabel.setTextSize(23 * k * s);
        float room = cell.width() - 16 * k, wide = drawerLabel.measureText(it.label);
        // A long name ("Home Settings", an input you renamed) shrinks a little before it gets cut.
        if (wide > room) drawerLabel.setTextSize(Math.max(18 * k * s, 23 * k * s * room / wide));
        fitPaint.set(drawerLabel);
        String label = TextUtils.ellipsize(it.label, fitPaint, room, TextUtils.TruncateAt.END).toString();
        c.drawText(label, cx, cell.top + cell.height() * 0.8f, drawerLabel);
        drawerLabel.setTextSize(23 * k);
    }

    /** Weather for your location: now (large), the next 6 hours or 5 days, and sunrise and sunset. */
    private void drawWeatherCard(Canvas c, RectF r) {
        drawerCard(c, r);
        if (Ui.LEGACY) weatherSnapshot.draw(c, r, drawerCardsKey(), cc -> drawWeather(cc, r));
        else drawWeather(c, r);
    }

    private void drawWeather(Canvas c, RectF r) {
        refreshDrawerText();
        float x = r.left + 34 * k;
        c.drawText(weatherTitle, x, r.top + 54 * k, cardTitle);
        HomeData.Weather wx = textWeather;
        if (Double.isNaN(wx.temp)) {
            c.drawText(Ui.tr("No weather data right now."), x, r.top + 120 * k, cardDim);
            return;
        }
        if (!rainText.isEmpty()) {
            rainPaint.setColor(tone(L_FAINT, 0x99FFFFFF));   // the card's quiet tone, as the prices' note beside it
            c.drawText(rainText, r.right - 34 * k, r.top + 54 * k, rainPaint);
        }
        String symbol = Symbols.weather(wx.code, wx.isDay);
        float sw = Symbols.width(getContext(), symbol, 52 * k);
        Symbols.draw(getContext(), c, symbol, x + sw / 2, r.top + 132 * k, 52 * k, drawerInk(0.95f));
        c.drawText(nowTemp, x + sw + 18 * k - Ui.leftBearing(bigTemp, nowTemp), r.top + 170 * k, bigTemp);
        c.drawText(HomeData.condition(wx.code, wx.isDay), x, r.top + 220 * k, cardText);
        c.drawText(highLow, x, r.top + 258 * k, cardDim);
        float split = r.left + 392 * k;
        fill.setShader(null);
        fill.setColor(tone(0x1A000000, 0x24FFFFFF));
        c.drawRoundRect(split - k, r.top + 34 * k, split + k, r.bottom - 34 * k, k, k, fill);
        float hx = split + 30 * k;
        if (textDays) {
            float hw = (r.right - 30 * k - hx) / 5;
            for (int i = 0; i < wx.days.size() && i < 5; i++) {
                float hc = hx + hw * (i + 0.5f);
                c.drawText(dayText[i], hc, r.top + 96 * k, hourPaint);
                Symbols.draw(getContext(), c, Symbols.weather(wx.dayCode.get(i), true), hc, r.top + 142 * k, 30 * k, drawerInk(0.9f));
                // The high, then the low dimmed, centered together (closer than the next day, so the pairs read apart).
                float maxW = hourTemp.measureText(dayMaxText[i]), minW = dayLow.measureText(dayMinText[i]), gap = 6 * k;
                float left = hc - (maxW + gap + minW) / 2;
                c.drawText(dayMaxText[i], left + maxW / 2, r.top + 196 * k, hourTemp);
                c.drawText(dayMinText[i], left + maxW + gap + minW / 2, r.top + 196 * k, dayLow);
            }
        } else {
            float hw = (r.right - 30 * k - hx) / 6;
            for (int i = 0; i < wx.hours.size() && i < 6; i++) {
                float hc = hx + hw * (i + 0.5f);
                c.drawText(hourText[i], hc, r.top + 96 * k, hourPaint);
                Symbols.draw(getContext(), c, Symbols.weather(wx.hourCode.get(i), wx.hourDay.get(i)), hc, r.top + 142 * k, 30 * k, drawerInk(0.9f));
                c.drawText(hourTempText[i], hc, r.top + 196 * k, hourTemp);
            }
        }
        float sx = hx, base = r.top + 258 * k;
        if (wx.sunrise != 0) sx = sunItem(c, "sunrise", sunriseText, sx, base) + 36 * k;
        if (wx.sunset != 0) sunItem(c, "sunset", sunsetText, sx, base);
    }

    private void refreshDrawerText() {
        HomeData.Weather wx = data.weather;
        boolean settings = Prefs.version != textPrefs || !Ui.language.equals(textLanguage);
        textPrefs = Prefs.version;
        textLanguage = Ui.language;
        if (wx != textWeather || settings) {
            textWeather = wx;
            textRainMinute = -1;   // new weather or a new language: the rain text is built again, not a minute later
            weatherTitle = Prefs.city().isEmpty() ? Ui.tr("Weather") : Prefs.city();
            nowTemp = HomeData.degrees(wx.temp);
            highLow = HomeData.highLow(wx, "   ");
            textDays = Prefs.forecast().equals("days") && !wx.days.isEmpty();   // no days yet (an older forecast, offline): the hours
            for (int i = 0; textDays && i < wx.days.size() && i < 5; i++) {
                dayText[i] = HomeData.weekday(wx.days.get(i));
                dayMaxText[i] = HomeData.degrees(wx.dayMax.get(i));
                dayMinText[i] = HomeData.degrees(wx.dayMin.get(i));
            }
            for (int i = 0; !textDays && i < wx.hours.size() && i < 6; i++) {
                hourText[i] = HomeData.hour(wx.hours.get(i));
                hourTempText[i] = HomeData.degrees(wx.hourTemp.get(i));
            }
            sunriseText = Ui.trf("Sunrise {time}", "time", Ui.time(wx.sunrise));
            sunsetText = Ui.trf("Sunset {time}", "time", Ui.time(wx.sunset));
        }
        // From the hours already fetched: the first rain in them, and the count down to it ("Rain in 1 h"). Once a
        // minute: the count moves, and the text must not be built again on every frame.
        long minute = System.currentTimeMillis() / 60_000;
        if (minute != textRainMinute) {
            textRainMinute = minute;
            int rain = HomeData.rainInHours(wx, System.currentTimeMillis());
            rainText = rain < 0 ? "" : rain == 0 ? Ui.tr("Rain now") : Ui.trf("Rain in {hours} h", "hours", rain);
        }
        if (data.pricesAt != textPricesAt || minute != textMinute || settings) {
            textPricesAt = data.pricesAt;
            textMinute = minute;
            String stale = HomeData.staleness(data.pricesAt, 5 * 60_000L);
            staleText = stale.isEmpty() ? Ui.tr("24h change") : Ui.trf("quotes|{ago}", "ago", stale);
            for (int i = 0; i < HomeData.COINS.length; i++) {
                priceText[i] = HomeData.brl(data.prices[i]);
                changeText[i] = HomeData.change(data.changes[i]);
            }
        }
    }

    private float sunItem(Canvas c, String symbol, String label, float x, float base) {
        float size = 22 * k, sw = Symbols.width(getContext(), symbol, size);
        Symbols.draw(getContext(), c, symbol, x + sw / 2, base - Ui.halfCap(cardDim), size, tone(L_DIM, 0xB3FFFFFF));
        c.drawText(label, x + sw + 10 * k, base, cardDim);
        return x + sw + 10 * k + cardDim.measureText(label);
    }

    /** Prices in the configured currency with the 24 h change (green/red, like Apple's Stocks app). */
    private void drawQuotesCard(Canvas c, RectF r) {
        drawerCard(c, r);
        if (Ui.LEGACY) quotesSnapshot.draw(c, r, drawerCardsKey(), cc -> drawPrices(cc, r));
        else drawPrices(c, r);
    }

    /**
     * What the drawer cards show depends on: the data, the settings, the language, day or night, and the minute (the
     * sunrise and sunset, "12 min ago").
     */
    private String drawerCardsKey() {
        return data.weatherAt + "|" + data.pricesAt + "|" + Prefs.version + "|" + Ui.language + "|"
                + Float.floatToIntBits(dark()) + "|" + System.currentTimeMillis() / 60_000;
    }

    /**
     * Android 8 to 11: a drawer card's content (its text and symbols, not its glass) kept as a bitmap. The drawer is
     * redrawn on every frame of its focus animation, and laying that text out again took ~15 ms a frame on a Mi Box 3.
     */
    private static final class Snapshot {
        private Bitmap bitmap;
        private String key = "";

        void draw(Canvas c, RectF r, String key, Consumer<Canvas> content) {
            int left = Math.round(r.left), top = Math.round(r.top);
            int w = Math.max(1, Math.round(r.right) - left), h = Math.max(1, Math.round(r.bottom) - top);
            if (bitmap == null || bitmap.getWidth() != w || bitmap.getHeight() != h) {
                bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                this.key = "";
            }
            if (!key.equals(this.key)) {
                bitmap.eraseColor(0);
                Canvas cc = new Canvas(bitmap);
                cc.translate(-left, -top);
                content.accept(cc);
                this.key = key;
            }
            c.drawBitmap(bitmap, left, top, null);
        }
    }

    private final Snapshot weatherSnapshot = new Snapshot(), quotesSnapshot = new Snapshot();

    private void drawPrices(Canvas c, RectF r) {
        float x = r.left + 34 * k, right = r.right - 34 * k;
        refreshDrawerText();
        c.drawText(Ui.tr("Crypto"), x, r.top + 54 * k, cardTitle);
        c.drawText(staleText, right, r.top + 54 * k, cardDimRight);
        float cap = Ui.cap(cardText);
        int[] coins = HomeData.active();
        for (int j = 0; j < coins.length; j++) {
            int i = coins[j];
            float base = r.top + (110 + 52 * j) * k, mid = base - cap / 2;
            float gw = Glyphs.width(getContext(), HomeData.COINS[i], cap);
            Glyphs.coin(getContext(), c, HomeData.COINS[i], x + 14 * k, mid, cap, tone(L_DIM, 0xCCFFFFFF));
            c.drawText(HomeData.coinName(i), x + Math.max(gw, 28 * k) / 2 + 30 * k, base, cardText);
            c.drawText(priceText[i], right - 128 * k, base, pricePaint);
            double change = data.changes[i];
            if (Double.isNaN(change)) continue;
            int color = change >= 0 ? tone(0xFF248A3D, UP_COLOR) : tone(0xFFD70015, DOWN_COLOR);
            tmp.set(right - 108 * k, mid - 17 * k, right, mid + 17 * k);
            fill.setShader(null);
            fill.setColor(Ui.alpha(color, 0.2f));
            c.drawRoundRect(tmp, 17 * k, 17 * k, fill);
            changePaint.setColor(color);
            c.drawText(changeText[i], tmp.centerX(), mid + Ui.halfCap(changePaint), changePaint);
        }
    }

    // MARK: - Focus

    /** Sets the springs' targets from the current focus (snap: no animation). */
    private void retarget(boolean snap) {
        revealShelf(snap);
        // Only the group whose focus changed is redrawn (moving along the shelf doesn't redraw the hero or capsule).
        boolean tilesChanged = aim(tileFocus, !sheetOpen && zone == Z_SHELF ? shelfIndex : -1, snap);
        boolean statusChanged = aim(statusFocus, !sheetOpen && zone == Z_STATUS ? statusIndex : -1, snap);
        boolean drawerChanged = aim(drawerFocus, !sheetOpen && zone == Z_DRAWER ? drawerIndex : -1, snap);
        boolean heroChanged = heroFocus.target != (!sheetOpen && zone == Z_HERO ? 1 : 0);
        heroFocus.target = !sheetOpen && zone == Z_HERO ? 1 : 0;
        if (snap) heroFocus.snap(heroFocus.target);
        boolean topChanged = aim(topFocus, !sheetOpen && zone == Z_TOP ? topIndex : -1, snap);
        heroChanged |= aim(cardFocus, !sheetOpen && zone == Z_CARDS ? cardIndex : -1, snap) | topChanged;
        heroChanged |= aim(cardOpen, cardIndex, snap);
        float scrollTo = Math.max(0, cardIndex - 2);
        heroChanged |= cardScroll.target != scrollTo;
        cardScroll.target = scrollTo;
        if (snap) cardScroll.snap(scrollTo);
        if (picksMode() && !cards.isEmpty()) {
            handler.removeCallbacks(bgFollow);
            handler.postDelayed(bgFollow, BG_FOLLOW_MS);
        }
        heroChanged |= aim(watchFocus, !sheetOpen && zone == Z_WATCH ? watchIndex : -1, snap);
        updateTint();
        // The row scrolls so the focused card is at most the third one on screen.
        float watchTo = Math.max(0, Math.min(watchIndex - 2, watching.size() - 3));
        if (watchScroll.target != watchTo || snap) {
            heroChanged = true;
            if (snap) watchScroll.snap(watchTo); else watchScroll.target = watchTo;
        }
        statusChanged |= topChanged;
        tilesDirty |= snap || tilesChanged;
        statusDirty |= snap || statusChanged;
        heroDirty |= snap || heroChanged;
        drawerDirty |= snap || drawerChanged;
        spoken.focusMoved();
    }

    /** Aims a group's springs (only `focused` at 1); returns true if any target changed. */
    private static boolean aim(Spring[] springs, int focused, boolean snap) {
        boolean changed = false;
        for (int i = 0; i < springs.length; i++) {
            float target = i == focused ? 1 : 0;
            changed |= springs[i].target != target;
            springs[i].target = target;
            if (snap) springs[i].snap(target);
        }
        return changed;
    }

    // MARK: - "All Apps" sheet

    private void setOthers(List<HomeApps.Item> list) {
        others = list;
        gridFocus = new Spring[list.size()];
        for (int i = 0; i < gridFocus.length; i++) gridFocus[i] = new Spring(0.3f, 0.82f, 0);
        gridLabels = null;
        gridIndex = Math.min(gridIndex, Math.max(0, list.size() - 1));
        retargetGrid(true);
        gridDirty = true;
    }

    /** All Apps from the remote's button: opens the sheet, or closes it when it is already open. */
    void showAllApps() {
        if (!running) {   // pressed inside another app: All Apps on the way back, not the home screen
            allAppsOnResume = true;
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - allAppsAt < 400) return;   // one press can arrive twice (the Apps key and ACTION_ALL_APPS)
        allAppsAt = now;
        if (sheetOpen) {
            closeSheet();
            return;
        }
        reset(false);
        openSheet();
    }

    private boolean allAppsOnResume;
    /** All Apps reopened on the way back (after an uninstall): the next list read is shown even though it is open. */
    private boolean othersOnOpen;
    private long allAppsAt;

    /** The remote's Input key (RemoteKeys, through HomeActivity): the drawer on the first input, as the top button. */
    void showInputs() {
        if (!running) {
            inputsOnResume = true;
            return;
        }
        reset(false);
        openInputs();
    }

    private boolean inputsOnResume;

    private void openInputs() {
        openDrawer();
        for (int i = 0; i < drawerItems.size(); i++) {
            if (drawerItems.get(i).kind == HomeApps.INPUT) {
                drawerIndex = i;
                break;
            }
        }
        retarget(false);
    }

    private void openSheet() {
        sheetOpen = true;
        gridIndex = 0;
        scroll.snap(0);
        retargetGrid(true);
        retarget(false);
        sheet.target = 1;
        gridDirty = true;
    }

    private void closeSheet() {
        sheetOpen = false;
        othersOnOpen = false;
        if (HomeApps.showHidden) {   // the hidden apps go back out
            HomeApps.showHidden = false;
            appsStale = true;
            shelfEdited = true;
        }
        sheet.target = 0;
        retarget(false);
        if (shelfEdited) {     // the grid was kept as it was while open: apps that went to the shelf leave it now
            shelfEdited = false;
            reload();
        }
    }

    private void retargetGrid(boolean snap) {
        for (int i = 0; i < gridFocus.length; i++) {
            gridFocus[i].target = sheetOpen && i == gridIndex ? 1 : 0;
            if (snap) gridFocus[i].snap(gridFocus[i].target);
        }
        int rows = Math.max(1, (others.size() + COLUMNS - 1) / COLUMNS);
        int visible = Math.min(rows, VISIBLE_ROWS);
        int r = gridIndex / COLUMNS;
        float target = scroll.target;
        if (r < target) target = r;
        else if (r > target + visible - 1) target = r - visible + 1;
        scroll.target = Math.max(0, Math.min(rows - visible, target));
        if (snap) scroll.snap(scroll.target);
        spoken.focusMoved();
    }

    private void drawSheet(Canvas c) {
        c.drawColor(0xA8000000);
        float shift = scroll.value * GRID_ROW * k;
        c.drawText(Ui.tr("All Apps"), w / 2f, 124 * k - shift, sheetTitle);
        int n = others.size();
        if (gridLabels == null || gridLabels.length != n) {
            gridLabels = new String[n];
            for (int i = 0; i < n; i++) {
                gridLabels[i] = TextUtils.ellipsize(others.get(i).label, gridLabel, (GRID_W - 10) * k, TextUtils.TruncateAt.END).toString();
            }
        }
        float gridWidth = COLUMNS * GRID_W + (COLUMNS - 1) * GRID_GAP;
        float left = (1920 - gridWidth) / 2 * k;
        float gridTop = GRID_TOP * k;
        for (int i = 0; i < n; i++) {
            int r = i / COLUMNS, col = i % COLUMNS;
            float y = gridTop + r * GRID_ROW * k - shift;
            if (y > h || y + GRID_ROW * k < 0) continue;
            float x = left + col * (GRID_W + GRID_GAP) * k;
            gridCell.set(x, y, x + GRID_W * k, y + GRID_H * k);
            float f = gridFocus[i].value;
            drawCard(c, others.get(i), gridCell, GRID_RADIUS * k, f, 0.08f);
            if (sheetOpen && i == gridIndex) focusedCell.set(cell);
            gridLabel.setColor(blend(0x99FFFFFF, 0xFFFFFFFF, Ui.clamp(f)));
            c.drawText(gridLabels[i], gridCell.centerX(), gridCell.bottom + (40 + 6 * f) * k, gridLabel);
        }
    }

    /** 16:9 sheet card. Focused (the shelf's subtle focus): it grows, with a shadow, a soft sheen and a thin border. */
    private void drawCard(Canvas c, HomeApps.Item it, RectF base, float radius, float f, float grow) {
        float s = 1 + grow * f;
        float cx = base.centerX(), cy = base.centerY();
        cell.set(cx - base.width() * s / 2, cy - base.height() * s / 2, cx + base.width() * s / 2, cy + base.height() * s / 2);
        float r = radius * s;
        float fc = Ui.clamp(f);
        if (f > 0.01f) {
            tmp.set(cell);
            tmp.offset(0, 16 * k * f);
            shadow.setColor(Ui.alpha(0xFF000000, 0.55f * fc));
            shadows.draw(c, tmp, r, SHADOW_BLUR * k, shadow);
        }
        if (it.tile != null) roundImage(c, it.tile, it.tileShader, cell, r);
        if (f > 0.01f) {
            float bh = base.height();
            if (cardSheen == null || cardSheenH != bh) {
                cardSheen = new LinearGradient(0, -bh / 2, 0, 0, 0x1AFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
                cardSheenH = bh;
            }
            c.save();
            c.translate(cx, cy);
            c.scale(s, s);
            tmp.set(-base.width() / 2, -bh / 2, base.width() / 2, bh / 2);
            sheen.setShader(cardSheen);
            sheen.setAlpha(Math.round(255 * fc));
            c.drawRoundRect(tmp, radius, radius, sheen);
            sheen.setAlpha(255);
            c.restore();
        }
        if (fc < 0.99f) {
            veil.setColor(Ui.alpha(0xFF000000, 0.08f * (1 - fc)));
            c.drawRoundRect(cell, r, r, veil);
        }
        border.setColor(0x14FFFFFF);
        c.drawRoundRect(cell, r, r, border);
        if (f > 0.01f) {
            rim.setShader(null);
            rim.setColor(Ui.alpha(0xFFFFFFFF, 0.4f * fc));
            rim.setStrokeWidth(1.5f * k);
            c.drawRoundRect(cell, r, r, rim);
            rim.setStrokeWidth(2.5f * k);
        }
    }

    // MARK: - Toasts

    void showToast(String text) {
        toasts.add(text);
        announceForAccessibility(text);
        wake();
    }

    /** Advances the toast queue; returns true while a toast fades in or out (animation). */
    private boolean tickToast(long up) {
        if (toast != null && up - toastAt > TOAST_MS) {
            toast = null;
            toastLayer.invalidate();
        }
        if (toast == null && toastPaint != null) {
            String next = toasts.poll();
            if (next != null) {
                toast = layout(next);
                toastAt = up;
            }
        }
        if (toast == null) return false;
        long age = up - toastAt;
        boolean fading = age < 350 || age > TOAST_MS - 450;
        if (fading) toastLayer.invalidate();
        return fading;
    }

    private float titleRight;   // where the top title ends (0: none), so toasts don't cover it

    private void drawToast(Canvas c) {
        if (toast == null) return;
        float age = (SystemClock.uptimeMillis() - toastAt) / 1000f;
        float a = Math.min(Ui.clamp(age / 0.3f), Ui.clamp((TOAST_MS / 1000f - age) / 0.4f));
        if (a <= 0) return;
        float padX = 28 * k, padY = 18 * k, icon = 26 * k, iconW = Symbols.width(getContext(), "bell", icon);
        float tw = toast.getWidth() + iconW + 16 * k, th = toast.getHeight();
        float toastTop = 64 * k - (1 - a) * 16 * k;
        // Centered, unless that covers the title (a long one, such as Continue Watching): then just right of it.
        float left = Math.max((w - tw) / 2f - padX, Math.min(titleRight + 40 * k, w - tw - 2 * padX - MARGIN * k));
        tmp.set(left, toastTop, left + tw + 2 * padX, toastTop + th + 2 * padY);
        int save = c.saveLayerAlpha(tmp.left - 4, tmp.top - 4, tmp.right + 4, tmp.bottom + 4, Math.round(255 * a));
        scene.glass(c, tmp, Math.min(tmp.height() / 2, 32 * k), SMOKE, 0.55f, 0, 0, 0.02f, 1);
        Symbols.draw(getContext(), c, "bell", tmp.left + padX + iconW / 2, tmp.centerY(), icon, 0xEBFFFFFF);
        c.translate(tmp.left + padX + iconW + 16 * k, tmp.top + padY);
        toast.draw(c);
        c.restoreToCount(save);
    }

    private StaticLayout layout(String text) {
        int max = Math.round(720 * k);
        int width = (int) Math.min(max, Math.ceil(Layout.getDesiredWidth(text, toastPaint)));
        return StaticLayout.Builder.obtain(text, 0, text.length(), toastPaint, Math.max(1, width))
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build();
    }

    /** New notices from the main process (mode switches, the check after the TV boots): those from the last 24 h. */
    private void checkNotices() {
        final Context c = getContext().getApplicationContext();
        LOADER.execute(() -> {
            JSONArray list = HomeMode.state(c).optJSONArray("notices");
            if (list == null) return;
            long seen = ui.getLong("seenNotice", 0), newest = seen;
            long cutoff = System.currentTimeMillis() - 24 * 3600_000L;
            final List<String> fresh = new ArrayList<>();
            for (int i = list.length() - 1; i >= 0; i--) {   // the list comes newest first
                JSONObject o = list.optJSONObject(i);
                if (o == null) continue;
                long at = o.optLong("at");
                if (at <= seen || at < cutoff) continue;
                fresh.add(o.optString("text"));
                newest = Math.max(newest, at);
            }
            if (newest > seen) ui.edit().putLong("seenNotice", newest).apply();
            if (!fresh.isEmpty()) handler.post(() -> { for (String t : fresh) showToast(t); });
        });
    }

    // MARK: - Lists (in the background, so returning to the home screen isn't delayed)

    private void reload() {
        final Context c = getContext().getApplicationContext();
        final int orderAtLoad = orderRevision;
        // The shelf and All Apps (100 to 500 ms of package queries on a TV) only when they can have changed.
        long up = SystemClock.uptimeMillis();
        final boolean apps = appsStale || Prefs.version != appsVersion || Ui.generation != appsGeneration
                || up - appsAt > APPS_MAX_AGE_MS;
        if (apps) {
            appsStale = false;
            appsVersion = Prefs.version;
            appsGeneration = Ui.generation;
            appsAt = up;
        }
        // Without a full reload, "Last opened first" still reads the list again: an app opened from the screensaver in
        // another process (Android 11 to 12L) changed only the file.
        final List<HomeApps.Item> from = !apps && Prefs.shelfRecent() ? shelf : null;
        LOADER.execute(() -> {
            final List<HomeApps.Item> s = apps ? HomeApps.shelf(c, true) : null;
            final List<HomeApps.Item> recent = from != null ? Recent.order(c, from) : null;
            final List<HomeApps.Item> st = statusList(c);
            final List<HomeApps.Item> d = drawerList(c);
            final List<HomeApps.Item> o = apps ? HomeApps.others(c) : null;
            final List<HomeApps.Item> top = apps ? HomeApps.topButtons(c) : null;   // they change with Prefs too
            // Only read when it's shown: with the picks or the clock, Continue Watching costs nothing.
            final String mode = Prefs.topContent();
            final boolean allowed = WatchNext.allowed(c);
            final List<WatchNext.Item> w = mode.equals(Prefs.TOP_CONTINUE) ? WatchNext.load(c) : new ArrayList<>();
            handler.post(() -> {
                // A provider/package refresh must not cancel a drag or undo a move that was just saved.
                boolean keepOrder = reordering || pendingOrderSaves > 0 || orderAtLoad != orderRevision;
                if (top != null && !keepOrder) setLightButtons(top);
                setTopContent(mode, w, allowed);
                if (s != null && !keepOrder) setShelf(s);
                else if (s == null && recent != null && shelf == from && !keepOrder) showRecent(recent);
                if (apps && keepOrder) appsStale = true;
                setStatusItems(st);
                setDrawerItems(d);
                if (o != null && (!sheetOpen || othersOnOpen)) {
                    othersOnOpen = false;
                    setOthers(o);
                } else if (o != null) appsStale = true;   // All Apps is open: its list comes next time
            });
        });
    }

    /** Apps installed, removed or updated (also while another app is open): the next reload reads them again. */
    private final LauncherApps.Callback packages = new LauncherApps.Callback() {
        @Override public void onPackageAdded(String pkg, UserHandle user) { appsChanged(); }
        @Override public void onPackageRemoved(String pkg, UserHandle user) { appsChanged(); }
        @Override public void onPackageChanged(String pkg, UserHandle user) { appsChanged(); }
        @Override public void onPackagesAvailable(String[] pkgs, UserHandle user, boolean replacing) { appsChanged(); }
        @Override public void onPackagesUnavailable(String[] pkgs, UserHandle user, boolean replacing) { appsChanged(); }
    };

    private void appsChanged() {
        appsStale = true;
        if (running) reloadSoon();
    }

    // MARK: - Keys: only the arrows, OK, Back and Settings (system keys pass through to the system)

    /** A mouse (or a touch screen) clicks what is under it, like OK on the focused item. */
    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchX = e.getX();
                touchY = e.getY();
                return true;
            case MotionEvent.ACTION_UP:
                if (Math.hypot(e.getX() - touchX, e.getY() - touchY) < 24 * k) tap(e.getX(), e.getY());
                return true;
            default:
                return true;
        }
    }

    /** A mouse moves the focus to what is under the pointer, like a trackpad on tvOS. */
    @Override public boolean onHoverEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_HOVER_MOVE) hover(e.getX(), e.getY());
        return true;
    }

    /** The mouse wheel moves through the shelf, the cards, the drawer and All Apps. */
    @Override public boolean onGenericMotionEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_SCROLL) {
            float v = e.getAxisValue(MotionEvent.AXIS_VSCROLL);
            if (v != 0) {
                wheel(v < 0 ? 1 : -1);
                return true;
            }
        }
        return super.onGenericMotionEvent(e);
    }

    /**
     * The item the pointer was last over (zone * 1000 + index, -1: none). Hover moves the focus only when the pointer
     * comes onto another item, as LG's mouseover does: a resting pointer nudged by a hand (an air mouse) doesn't pull
     * the focus back from where the arrows took it.
     */
    private int hovered = -1;
    private static final int H_MENU = 7, H_GRID = 8;   // hover's codes for the menu's rows and All Apps' cells

    /** True when the pointer has just come onto (zone, index); index -1 (nothing there) only forgets the last one. */
    private boolean entered(int zone, int index) {
        int code = index < 0 ? -1 : zone * 1000 + index;
        if (code == hovered) return false;
        hovered = code;
        return code >= 0;
    }

    private void hover(float x, float y) {
        wake();
        if (reordering) return;
        if (menuOpen) {   // only the menu's rows: what's behind it stays as it was
            int row = menuAt(x, y);
            if (entered(H_MENU, row)) moveMenu(row - menuIndex);
            return;
        }
        if (sheetOpen) {
            int hit = gridAt(x, y, true);
            if (entered(H_GRID, hit) && hit != gridIndex) {
                gridIndex = hit;
                retargetGrid(false);
                gridDirty = true;
            }
            return;
        }
        if (drawerOpen) {
            int hit = hit(drawerRects, x, y);
            if (entered(Z_DRAWER, hit) && (zone != Z_DRAWER || drawerIndex != hit)) {
                zone = Z_DRAWER;
                drawerIndex = hit;
                retarget(false);
            }
            return;
        }
        int z = Z_TOP, hit = topAt(x, y);
        if (hit < 0) {
            z = Z_CARDS;
            hit = cardAt(x, y, true);
        }
        if (hit < 0) {
            z = Z_WATCH;
            hit = watchAt(x, y, true);
        }
        if (hit < 0) {
            z = Z_SHELF;
            hit = tileAt(x, y);
        }
        if (!entered(z, hit)) return;
        int now = zone == Z_TOP ? topIndex : zone == Z_CARDS ? cardIndex : zone == Z_WATCH ? watchIndex : shelfIndex;
        if (zone == z && now == hit) return;
        zone = z;
        if (z == Z_TOP) {
            topIndex = hit;
            if (hit < TABS) selectTab(hit);   // as with the arrows (and on LG): focusing a tab selects it
        } else if (z == Z_CARDS) {
            cardIndex = hit;
        } else if (z == Z_WATCH) {
            watchIndex = hit;
        } else {
            shelfIndex = hit;
        }
        retarget(false);
    }

    private void wheel(int dir) {
        wake();
        if (reordering) return;   // the arrows move the lifted app; the wheel would move the focus off it
        if (menuOpen) {
            moveMenu(dir);
        } else if (sheetOpen) {
            int next = Math.max(0, Math.min(others.size() - 1, gridIndex + dir * COLUMNS));
            if (next != gridIndex) {
                gridIndex = next;
                retargetGrid(false);
                gridDirty = true;
            }
        } else if (drawerOpen) {
            int next = Math.max(0, Math.min(drawerItems.size() - 1, drawerIndex + dir));
            if (next != drawerIndex) {
                zone = Z_DRAWER;
                drawerIndex = next;
                retarget(false);
            }
        } else if (zone == Z_CARDS && !cards.isEmpty()) {
            int next = Math.max(0, Math.min(cards.size() - 1, cardIndex + dir));
            if (next != cardIndex) {
                cardIndex = next;
                retarget(false);
            }
        } else if (zone == Z_WATCH && !watching.isEmpty()) {
            int next = Math.max(0, Math.min(watching.size() - 1, watchIndex + dir));
            if (next != watchIndex) {
                watchIndex = next;
                retarget(false);
            }
        } else if (!shelf.isEmpty()) {
            int next = Math.max(0, Math.min(shelf.size() - 1, shelfIndex + dir));
            if (next != shelfIndex) {
                zone = Z_SHELF;
                shelfIndex = next;
                retarget(false);
            }
        }
    }

    private void tap(float x, float y) {
        wake();
        if (reordering) return;
        if (menuOpen) {   // a click on a row picks it; anywhere else closes the menu (never what's behind it)
            int row = menuAt(x, y);
            if (row < 0) {
                closeMenu(false);
                click.move();
                return;
            }
            menuIndex = row;
            menuPick.target = row;
            pickMenu();
            return;
        }
        if (sheetOpen) {
            int hit = gridAt(x, y, false);
            if (hit >= 0) {
                gridIndex = hit;
                retargetGrid(false);
                click.move();
                gridDirty = true;
                activate();
            }
            return;
        }
        if (drawerOpen) {
            int hit = hit(drawerRects, x, y);
            if (hit >= 0) {
                zone = Z_DRAWER;
                drawerIndex = hit;
                retarget(false);
                activate();
            }
            return;
        }
        if (gamesShown() && (gFilterRect.contains(x, y) || gTableRect.contains(x, y) || gRefreshRect.contains(x, y))) {
            zone = Z_GAMES;
            gFocus = gFilterRect.contains(x, y) ? G_FILTER : gTableRect.contains(x, y) ? G_TABLE : G_REFRESH;
            gamesFocus();
            retarget(false);
            activate();
            return;
        }
        int hit = topAt(x, y);
        if (hit >= 0) {
            zone = Z_TOP;
            topIndex = hit;
            retarget(false);
            activate();
            return;
        }
        hit = cardAt(x, y, false);
        if (hit >= 0) {
            zone = Z_CARDS;
            cardIndex = hit;
            retarget(false);
            activate();
            return;
        }
        hit = watchAt(x, y, false);
        if (hit >= 0) {
            zone = Z_WATCH;
            watchIndex = hit;
            retarget(false);
            activate();
            return;
        }
        hit = tileAt(x, y);
        if (hit >= 0) {
            zone = Z_SHELF;
            shelfIndex = hit;
            retarget(false);
            activate();
        }
    }

    /** The menu's row under a point, if any. */
    private int menuAt(float x, float y) {
        for (int i = menuFirst; i < Math.min(menuOptions.length, menuFirst + MENU_ROWS); i++) {
            menuRow(i, hitBox);
            if (hitBox.contains(x, y)) return i;
        }
        return -1;
    }

    /**
     * The tab or round button under a point: the tabs only with the picks, and only the buttons there now (a shorter
     * list leaves the old places of the others in topRects).
     */
    private int topAt(float x, float y) {
        int hit = hit(topRects, x, y);
        return hit >= TABS + lightButtons.size() || hit >= 0 && hit < TABS && !picksMode() ? -1 : hit;
    }

    /**
     * The picks' card under a point, if any. Hovering (`still`) only takes a card that keeps its row where it is: the
     * row scrolls so the focused card is the third (retarget), so hovering the one peeking in at the edge, or the first
     * one of a scrolled row, would slide the next one under the pointer, and the focus would run along the row as the
     * pointer moves. A click takes any card.
     */
    private int cardAt(float x, float y, boolean still) {
        int hit = hit(cardRects, x, y);
        if (hit < 0 || hit >= cards.size()) return -1;
        return still && Math.max(0, hit - 2) != cardScroll.target ? -1 : hit;
    }

    /** The Continue Watching card under a point, if any (only the ones on screen; `still` as in cardAt). */
    private int watchAt(float x, float y, boolean still) {
        if (!continueMode()) return -1;
        for (int i = 0; i < watching.size(); i++) {
            watchRect(i, hitBox);
            if (hitBox.left > w || hitBox.right <= watchLeftEdge()) continue;
            if (!hitBox.contains(x, y)) continue;
            return still && Math.max(0, Math.min(i - 2, watching.size() - 3)) != watchScroll.target ? -1 : i;
        }
        return -1;
    }

    /**
     * The shelf tile under a point, if any: only the ones on screen. The next tile's place is just past the glass, at the
     * screen's edge, and a pointer resting there would scroll the shelf one app at a time to its end.
     */
    private int tileAt(float x, float y) {
        int last = Math.min(tileRects.length, shelfFirst + Math.min(shelf.size(), shelfVisible));
        for (int i = shelfFirst; i < last; i++) if (tileRects[i].contains(x, y)) return i;
        return -1;
    }

    private static int hit(RectF[] rects, float x, float y) {
        for (int i = 0; i < rects.length; i++) if (!rects[i].isEmpty() && rects[i].contains(x, y)) return i;
        return -1;
    }

    /**
     * The All Apps cell under a point, if any (the sheet's own layout, scrolled). Hovering (`still`) only takes the
     * rows on screen: a row peeks in at the bottom (and at the top once scrolled), and focusing it would scroll the
     * next one under the pointer (retargetGrid's rows).
     */
    private int gridAt(float x, float y, boolean still) {
        float gridWidth = COLUMNS * GRID_W + (COLUMNS - 1) * GRID_GAP;
        float left = (1920 - gridWidth) / 2 * k, top = GRID_TOP * k - scroll.value * GRID_ROW * k;
        float cw = GRID_W * k, ch = GRID_H * k, gap = GRID_GAP * k, row = GRID_ROW * k;
        for (int i = 0; i < others.size(); i++) {
            int r = i / COLUMNS, col = i % COLUMNS;
            float x0 = left + col * (cw + gap), y0 = top + r * row;
            if (x >= x0 && x < x0 + cw && y >= y0 && y < y0 + ch) {
                if (still && (r < scroll.target || r > scroll.target + VISIBLE_ROWS - 1)) return -1;
                focusedCell.set(x0, y0, x0 + cw, y0 + ch);
                return i;
            }
        }
        return -1;
    }

    boolean onKey(KeyEvent e) {
        wake();
        if (menuOpen) return menuKey(e);
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (recents != null && recents.isOpen()) {   // not as it fades out: an OK or ▲ then is the home screen's, not a card's
            int was = recents.focus();
            boolean handled = recents.key(e);
            recentLayer.invalidate();
            if (recents.focus() != was) spoken.focusMoved();
            if (!recents.visible() || recents.count() == 0) spoken.readAgain();
            return handled;
        }
        if (down && e.getKeyCode() == KeyEvent.KEYCODE_APP_SWITCH && !Prefs.recents().equals("off")) {
            openRecents();
            return true;
        }
        if (reordering) return reorderKey(e, down);
        int code = e.getKeyCode();
        if (down && code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER
                && code != KeyEvent.KEYCODE_NUMPAD_ENTER) {
            holdArmed = false;      // another key while OK is held: no move mode, no menu
            handler.removeCallbacks(holdStart);
        }
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (down) move(-1, 0);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (down) move(1, 0);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (down) move(0, -1);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down) move(0, 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                // Opens on release, and only if the press happened here: the release of an OK pressed inside another
                // app opens nothing.
                // Held (~0.5 s) on a shelf app: move mode; on an app in All Apps: on or off the shelf; on a Continue
                // Watching card: its menu. A timer, since not every remote repeats a held key, or the long-press repeat,
                // whichever comes first; the release after a hold opens nothing.
                if (down) {
                    if (e.getRepeatCount() == 0) {
                        okDown = true;
                        okHeld = false;
                        handler.removeCallbacks(holdStart);
                        holdArmed = sheetOpen ? canToggleShelf(gridIndex) : canShelfMenu() || canReorder() || canHold();
                        if (holdArmed) handler.postDelayed(holdStart, HOLD_MS);
                    } else if (okDown && holdArmed && e.isLongPress()) {
                        hold();
                    }
                } else {
                    holdArmed = false;
                    handler.removeCallbacks(holdStart);
                    if (okDown && !okHeld && !e.isCanceled() && spoken.keyClick()) activate();
                    okDown = okHeld = false;
                }
                return true;
            case KeyEvent.KEYCODE_SETTINGS:
            case KeyEvent.KEYCODE_NOTIFICATION:
                // The remote's Settings button opens TV Settings; ours stay on the gear on screen. TCL's and Hisense's
                // gear (NOTIFICATION) is a Remote Buttons choice (RemoteKeys, first): with Nothing, the key is left alone.
                // Where the system takes the key first, it never gets here.
                if (RemoteKeys.HISENSE || RemoteKeys.TCL) return false;
                if (down && e.getRepeatCount() == 0) HomeApps.open(activity, HomeApps.tvSettings(), this, w / 2, h / 2, 1, 1);
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (down) {
                    if (e.getRepeatCount() == 0) backDown = true;
                } else {
                    if (backDown && !e.isCanceled()) back();
                    backDown = false;
                }
                return true;
            default:
                return false;
        }
    }

    private void back() {
        if (sheetOpen) {
            closeSheet();
        } else if (zone == Z_DRAWER || zone == WIDGETS) {
            closeDrawer();
            retarget(false);
        } else if (zone != Z_SHELF) {
            if (zone == Z_GAMES || zone == Z_INFO) {
                heroDirty = true;
                heroLayer.invalidate();
            }
            zone = Z_SHELF;
            retarget(false);
        } else {
            return;
        }
        click.move();
    }

    private void move(int dx, int dy) {
        if (sheetOpen) {
            moveGrid(dx, dy);
            return;
        }
        if (moveLight(dx, dy)) return;
        switch (zone) {
            case Z_SHELF:
                if (dx != 0) {
                    int next = Math.max(0, Math.min(shelf.size() - 1, shelfIndex + dx));
                    if (next == shelfIndex) return;
                    shelfIndex = next;
                } else if (dy < 0) {
                    if (hero != null && hero.button) {
                        zone = Z_HERO;
                    } else if (!statusItems.isEmpty()) {
                        zone = Z_STATUS;
                        statusIndex = shelf.isEmpty() ? 0 : nearest(statusRects, tileRects[shelfIndex].centerX());
                    } else {
                        return;
                    }
                } else {
                    // This fork: no bottom drawer from the shelf (All Apps and both settings are top buttons now).
                    return;
                }
                break;
            case Z_HERO:
                if (dx != 0) {
                    if (!browse(dx)) return;
                } else if (dy < 0) {
                    if (statusItems.isEmpty()) return;
                    zone = Z_STATUS;
                    statusIndex = 0;
                } else {
                    zone = Z_SHELF;
                }
                break;
            case Z_STATUS:
                if (dx != 0) {
                    int next = Math.max(0, Math.min(statusItems.size() - 1, statusIndex + dx));
                    if (next == statusIndex) return;
                    statusIndex = next;
                } else if (dy > 0) {
                    if (hero != null && hero.button) {
                        zone = Z_HERO;
                    } else {
                        zone = Z_SHELF;
                        if (!shelf.isEmpty()) shelfIndex = nearest(tileRects, statusRects[statusIndex].centerX());
                    }
                } else {
                    return;
                }
                break;
            case WIDGETS: {
                List<Integer> on = widgets();
                int at = on.indexOf(widgetIndex);
                if (dy < 0 || at < 0) {
                    zone = Z_DRAWER;
                } else if (dx != 0 && at + dx >= 0 && at + dx < on.size()) {
                    widgetIndex = on.get(at + dx);
                } else {
                    return;
                }
                break;
            }
            default:
                if (dx != 0) {
                    int next = Math.max(0, Math.min(drawerItems.size() - 1, drawerIndex + dx));
                    if (next == drawerIndex) return;
                    drawerIndex = next;
                } else if (dy < 0) {
                    closeDrawer();
                } else if (talkBack() && !widgets().isEmpty()) {
                    // Only with TalkBack: the widgets are there to be read, and this is how it gets to them.
                    zone = WIDGETS;
                    widgetIndex = widgets().get(0);
                } else {
                    return;
                }
                break;
        }
        retarget(false);
        click.move();
    }

    private static int nearest(RectF[] rects, float x) {
        int best = 0;
        float bestDistance = Float.MAX_VALUE;
        for (int i = 0; i < rects.length; i++) {
            float d = Math.abs(rects[i].centerX() - x);
            if (d < bestDistance) {
                bestDistance = d;
                best = i;
            }
        }
        return best;
    }

    private void moveGrid(int dx, int dy) {
        int n = others.size();
        if (n == 0) return;
        int r = gridIndex / COLUMNS, col = gridIndex % COLUMNS;
        int rows = (n + COLUMNS - 1) / COLUMNS;
        int next = gridIndex;
        if (dx != 0) {
            int candidate = gridIndex + dx;
            if (candidate >= 0 && candidate < n && candidate / COLUMNS == r) next = candidate;
        } else {
            int targetRow = r + dy;
            if (targetRow >= 0 && targetRow < rows) next = Math.min(n - 1, targetRow * COLUMNS + col);
        }
        if (next == gridIndex) return;
        gridIndex = next;
        retargetGrid(false);
        click.move();
        gridDirty = true;
    }

    /** Home pressed twice (HomeActivity). */
    void showRecents() {
        openRecents();
    }

    /** Recent Apps over a blurred copy of the screen (without the copy, over a dark veil). */
    private void openRecents() {
        if (recents == null) {
            recents = new RecentApps(activity, new RecentApps.Host() {
                @Override public void open(HomeApps.Item item) {
                    handler.post(() -> {
                        if (!HomeApps.open(activity, item, HomeView.this, getWidth() / 2, getHeight() / 2, 1, 1)) {
                            showToast(Ui.trf("Couldn't open {app}.", "app", item.label));
                        }
                    });
                }
                @Override public void repaint() {
                    recentLayer.postInvalidate();
                    handler.post(() -> { wake(); spoken.readAgain(); });   // the list arrived: TalkBack reads the cards
                }
            }, k);
        }
        ScreenBlur.capture(activity, handler, blurred -> {
            recents.setBackdrop(blurred);
            recents.open();
            recentLayer.setVisibility(VISIBLE);
            recentLayer.invalidate();
            spoken.readAgain();
            wake();
        });
    }

    private void activate() {
        wake();
        if (!menuOpen && zone == Z_GAMES && !sheetOpen && gFocus != G_LIST) {
            pressGames();
            return;
        }
        if (!menuOpen && (zone == Z_GAMES || zone == Z_INFO)) return;   // the games and the box are only read
        if (reordering) {   // TalkBack's click while moving an app: drop it
            dropReorder();
            return;
        }
        if (menuOpen) {
            pickMenu();
            return;
        }
        HomeApps.Item it;
        RectF r;
        if (!sheetOpen && zone == WIDGETS) return;   // a widget is only read
        if (sheetOpen) {
            if (others.isEmpty()) return;
            it = others.get(gridIndex);
            r = focusedCell;
            if (it.kind == HomeApps.HIDDEN_APPS) {   // this fork: the hidden apps in the grid, or out again
                click.open();
                HomeApps.showHidden = !HomeApps.showHidden;
                refreshGrid();
                return;
            }
        } else if (zone == Z_HERO) {
            Recs.Pick p = currentPick();
            if (p == null || p.pkg == null) return;
            it = HomeApps.app(p.pkg, Recs.serviceName(p), p.link);
            r = heroButton;
        } else if (zone == Z_STATUS) {
            if (statusItems.isEmpty()) return;
            it = statusItems.get(statusIndex);
            r = statusRects[statusIndex];
        } else if (zone == Z_DRAWER) {
            if (drawerItems.isEmpty()) return;
            it = drawerItems.get(drawerIndex);
            r = drawerRects[drawerIndex];
        } else if (zone == Z_TOP) {
            if (topIndex == LIVE_TAB) {
                openLiveTv();
                return;
            }
            if (topIndex < TABS) {
                selectTab(topIndex);
                return;
            }
            it = lightButtons.get(topIndex - TABS);
            r = topRects[topIndex];
        } else if (zone == Z_WATCH) {
            if (watchIndex >= watching.size()) return;
            click.open();
            openWatching(watching.get(watchIndex));
            return;
        } else if (zone == Z_CARDS) {
            Recs.Pick p = cardIndex < cards.size() ? cards.get(cardIndex) : null;
            if (p == null || p.pkg == null) return;
            it = HomeApps.app(p.pkg, Recs.serviceName(p), p.link);
            r = cardRects[cardIndex];
        } else {
            if (shelf.isEmpty()) return;
            it = shelf.get(shelfIndex);
            r = tileRects[shelfIndex];
        }
        click.open();
        if (it.kind == HomeApps.RECENTS) {
            openRecents();
            return;
        }
        if (it.kind == HomeApps.HOME_ASSISTANT) {
            pressHome(it);
            return;
        }
        if (it.kind == HomeApps.ALL_APPS) {
            openSheet();
            return;
        }
        if (it.kind == HomeApps.INPUTS) {
            openInputs();
            return;
        }
        boolean opened = HomeApps.open(activity, it, this, Math.round(r.left), Math.round(r.top),
                Math.round(r.width()), Math.round(r.height()));
        if (!opened) showToast(Ui.trf("Couldn't open {app}.", "app", it.label));
    }

    // MARK: - Holding OK: All Apps puts the app on the shelf or takes it off; on the shelf, the app is lifted to move;
    // on a Continue Watching card, its menu opens

    private void hold() {
        if (sheetOpen) {
            handler.removeCallbacks(holdStart);
            holdArmed = false;
            okDown = false;     // the menu gets keys now: this press's release must not pick an option
            showAppMenu();
        } else if (canShelfMenu()) {
            handler.removeCallbacks(holdStart);
            holdArmed = false;
            okDown = false;
            showShelfMenu();
        } else if (canReorder()) {
            startReorder();
        } else if (canHold()) {
            handler.removeCallbacks(holdStart);
            holdArmed = false;
            okDown = false;     // the menu gets keys now: this press's release must not pick an option
            showMenu();
        }
    }

    /** TalkBack's long click on an app in All Apps (once per press, if the remote's hold also arrives). */
    private void a11yHold() {
        if (SystemClock.uptimeMillis() - toggledAt < 1000) return;
        if (okDown) okHeld = true;     // the remote's release must not open the app
        toggledAt = SystemClock.uptimeMillis();
        showAppMenu();
    }

    private boolean canToggleShelf(int i) {
        if (!sheetOpen || i >= others.size()) return false;
        HomeApps.Item it = others.get(i);
        return it.kind == HomeApps.APP && it.pkg != null;
    }

    /** Puts the focused app at the end of the shelf, or takes it off if it's there; a toast says which. */
    private void toggleShelf() {
        handler.removeCallbacks(holdStart);
        holdArmed = false;
        if (!canToggleShelf(gridIndex)) return;
        okHeld = true;
        toggledAt = SystemClock.uptimeMillis();
        final HomeApps.Item it = others.get(gridIndex);
        final Context c = getContext().getApplicationContext();
        click.open();
        LOADER.execute(() -> {
            // On the shelf means shown there: installed and within the limit, as in Settings > Shelf.
            List<String> list = new ArrayList<>(HomeApps.shelfPackages(c));
            PackageManager pm = c.getPackageManager();
            int max = HomeApps.maxShelf(c), shown = 0;
            boolean on = false;
            for (String p : list) {
                if (shown >= max) break;
                if (HomeApps.launchIntent(pm, p) == null) continue;
                shown++;
                on |= p.equals(it.pkg);
            }
            final String text;
            list.remove(it.pkg);
            if (on) {
                text = Ui.trf("Removed from the shelf: {app}", "app", it.label);
            } else {
                if (shown >= max) {
                    handler.post(() -> showToast(Ui.tr("The shelf is full. Make room in Free My TV › Shelf.")));
                    return;
                }
                list.add(it.pkg);
                text = Ui.trf("Added to the shelf: {app}", "app", it.label);
            }
            Prefs.setShelf(list);   // here, so the next hold reads the new list
            handler.post(() -> {
                shelfEdited = true;
                showToast(text);
                reload();
            });
        });
    }

    // MARK: - Moving shelf apps and top buttons

    private boolean canReorder() {
        if (sheetOpen || menuOpen) return false;
        if (zone == Z_TOP) return topIndex >= TABS && topIndex < TABS + lightButtons.size() && lightButtons.size() > 1;
        // "Last opened first" places the shelf's apps itself
        if (zone != Z_SHELF || shelfIndex >= shelf.size() || shelf.size() < 2 || Prefs.shelfRecent()) return false;
        HomeApps.Item it = shelf.get(shelfIndex);
        return it.kind == HomeApps.APP && it.pkg != null;
    }

    private void startReorder() {
        handler.removeCallbacks(holdStart);
        holdArmed = false;
        if (reordering || !canReorder()) return;
        cancelReorder(true);   // settle an earlier drop before lifting another row
        wake();
        reorderTop = zone == Z_TOP;
        orderRevision++;
        reordering = reorderAnim = okHeld = true;
        reorderOrigin = new ArrayList<>(reorderTop ? lightButtons : shelf);
        liftIndex = reorderTop ? topIndex - TABS : shelfIndex;
        reorderAt = SystemClock.uptimeMillis();
        moveLift.target = 1;
        click.open();
        showToast(Ui.tr("← → to move · OK to drop · Back to cancel"));
        retarget(false);    // TalkBack reads "Moving <app>, position i of n"
    }

    /** Keys while moving an app: nothing else on the home screen gets them (system keys still go to the system). */
    private boolean reorderKey(KeyEvent e, boolean down) {
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (down) shiftReorder(e.getKeyCode() == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                // The press that lifted the app is still held: its repeats and release do nothing; a new press drops it.
                if (down && e.getRepeatCount() == 0) {
                    okDown = okHeld = false;
                    dropReorder();
                } else if (!down) {
                    okDown = okHeld = false;
                }
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (down) {
                    if (e.getRepeatCount() == 0) backDown = true;
                } else {
                    if (backDown && !e.isCanceled()) {
                        cancelReorder(false);
                        click.move();
                    }
                    backDown = false;
                }
                return true;
            default:
                return false;
        }
    }

    /** Swaps the lifted app with its neighbor; both slide from where they are to their new slots. */
    private void shiftReorder(int dx) {
        if (reorderTop) {
            int i = topIndex - TABS, j = i + dx;
            if (j < 0 || j >= lightButtons.size()) return;
            java.util.Collections.swap(lightButtons, i, j);
            Spring focus = topFocus[TABS + i];
            topFocus[TABS + i] = topFocus[TABS + j];
            topFocus[TABS + j] = focus;
            Spring slide = topSlide[i];
            topSlide[i] = topSlide[j];
            topSlide[j] = slide;
            float d = topRects[TABS + i].left - topRects[TABS + j].left;
            topSlide[j].value += d;
            topSlide[i].value -= d;
            topIndex = TABS + j;
            liftIndex = j;
            reorderAnim = statusDirty = true;
            wake();
            retarget(false);
            click.move();
            return;
        }
        int i = shelfIndex, j = i + dx;
        if (j < 0 || j >= shelf.size()) return;
        HomeApps.Item it = shelf.get(i);
        shelf.set(i, shelf.get(j));
        shelf.set(j, it);
        Spring f = tileFocus[i];
        tileFocus[i] = tileFocus[j];
        tileFocus[j] = f;
        Spring s = tileSlide[i];
        tileSlide[i] = tileSlide[j];
        tileSlide[j] = s;
        float d = tileRects[i].left - tileRects[j].left;
        tileSlide[j].value += d;
        tileSlide[i].value -= d;
        if (tileShaders.length == shelf.size()) {
            LinearGradient g = tileShaders[i];
            tileShaders[i] = tileShaders[j];
            tileShaders[j] = g;
        }
        shelfIndex = liftIndex = j;
        reorderAnim = true;
        wake();
        retarget(false);
        click.move();
    }

    /** OK: drops the item where it is and saves that row's new order. */
    private void dropReorder() {
        if (!reordering) return;
        reordering = false;
        orderRevision++;
        moveLift.target = 0;
        List<HomeApps.Item> items = reorderTop ? lightButtons : shelf;
        boolean changed = false;
        for (int i = 0; i < items.size() && !changed; i++) changed = items.get(i) != reorderOrigin.get(i);
        reorderOrigin = null;
        click.open();
        retarget(false);
        if (!changed) { if (appsStale && running) reloadSoon(); return; }
        final List<String> order = new ArrayList<>();
        if (reorderTop) {
            for (HomeApps.Item it : lightButtons) order.add(it.key);
            // Unavailable buttons (for example a missing store) keep their saved slots.
            List<String> saved = Prefs.topButtons();
            Prefs.setTopButtons(VisibleOrder.replace(saved == null ? HomeApps.TOP_DEFAULT : saved, order));
            if (appsStale && running) reloadSoon();
            return;
        }
        for (HomeApps.Item it : shelf) order.add(it.pkg);
        final Context c = getContext().getApplicationContext();
        pendingOrderSaves++;
        LOADER.execute(() -> {
            // The saved list may hold more than the shelf shows (apps not installed, past the limit): the shown ones
            // take their new order in the same slots, the others stay where they were.
            List<String> all = HomeApps.shelfPackages(c), out = new ArrayList<>(all);
            int next = 0;
            for (int s = 0; s < out.size() && next < order.size(); s++) {
                if (order.contains(out.get(s))) out.set(s, order.get(next++));
            }
            if (next < order.size()) {
                out = new ArrayList<>(order);
                for (String p : all) if (!order.contains(p)) out.add(p);
            }
            final List<String> save = out;
            handler.post(() -> {
                Prefs.setShelf(save);
                pendingOrderSaves--;
                if (appsStale && running) reloadSoon();
            });
        });
    }

    /** Back, or leaving the home screen: the original order comes back (sliding, unless `snap`). */
    private void cancelReorder(boolean snap) {
        if (!reordering && !reorderAnim) return;
        if (reordering) {
            reordering = false;
            orderRevision++;
            moveLift.target = 0;
            int n = reorderTop ? lightButtons.size() : shelf.size();
            if (reorderTop && reorderOrigin != null && reorderOrigin.size() == n) {
                HomeApps.Item lifted = lightButtons.get(topIndex - TABS);
                Spring[] focus = new Spring[n], slide = new Spring[n];
                for (int a = 0; a < n; a++) {
                    int b = lightButtons.indexOf(reorderOrigin.get(a));
                    focus[a] = topFocus[TABS + b];
                    slide[a] = topSlide[b];
                    slide[a].value += topRects[TABS + b].left - topRects[TABS + a].left;
                }
                lightButtons.clear();
                lightButtons.addAll(reorderOrigin);
                for (int a = 0; a < n; a++) {
                    topFocus[TABS + a] = focus[a];
                    topSlide[a] = slide[a];
                }
                liftIndex = lightButtons.indexOf(lifted);
                topIndex = liftIndex + TABS;
                statusDirty = true;
            } else if (!reorderTop && reorderOrigin != null && reorderOrigin.size() == n) {
                HomeApps.Item lifted = shelf.get(shelfIndex);
                Spring[] focus = new Spring[n], slide = new Spring[n];
                LinearGradient[] shaders = tileShaders.length == n ? new LinearGradient[n] : tileShaders;
                for (int a = 0; a < n; a++) {
                    int b = shelf.indexOf(reorderOrigin.get(a));
                    focus[a] = tileFocus[b];
                    slide[a] = tileSlide[b];
                    slide[a].value += tileRects[b].left - tileRects[a].left;
                    if (shaders != tileShaders) shaders[a] = tileShaders[b];
                }
                shelf = reorderOrigin;
                tileFocus = focus;
                tileSlide = slide;
                tileShaders = shaders;
                shelfIndex = liftIndex = shelf.indexOf(lifted);
            }
            reorderOrigin = null;
            retarget(snap);
            if (appsStale && running) reloadSoon();
        }
        if (snap) {
            moveLift.snap(0);
            for (Spring s : tileSlide) s.snap(0);
            for (Spring s : topSlide) s.snap(0);
            wiggle = 0;
            liftIndex = -1;
            reorderAnim = false;
            reorderTop = false;
            statusDirty = true;
            tilesDirty = true;
        } else {
            wake();
        }
    }

    /** One frame of the move: the slides, the lift and the wiggle. Returns true while any of them moves. */
    private boolean stepReorder(float dt, long up) {
        boolean moving = step(tileSlide, dt) | step(topSlide, dt) | moveLift.step(dt);
        if (reordering || moveLift.value > 0.001f) {
            wiggle = WIGGLE_DEG * (float) Math.sin((up - reorderAt) * (2 * Math.PI / WIGGLE_MS));
            moving = true;
        } else {
            wiggle = 0;
        }
        reorderAnim = moving;
        if (!moving) { reorderTop = false; liftIndex = -1; }
        return moving;
    }

    // MARK: - TalkBack: every reachable item as a virtual node (Spoken). Id = group * 1000 + index + 1.

    /** The drawer's weather (0) and quotes (1) cards: read by TalkBack, never focused by the remote. */
    private static final int GRID = 9, WIDGETS = 8, MENU_ITEMS = 10, RECENT_CARDS = 11;

    private boolean recentsOpen() {
        return recents != null && recents.isOpen();   // not while it fades out: TalkBack reads the home screen again
    }

    private static int a11yId(int group, int index) {
        return group * 1000 + index + 1;
    }

    @Override public AccessibilityNodeProvider getAccessibilityNodeProvider() {
        return spoken;
    }

    private void a11yItems(List<Integer> out) {
        if (recentsOpen()) {   // it covers the screen: only its cards are read (or, with none, its message)
            for (int i = 0; i < Math.max(1, recents.count()); i++) out.add(a11yId(RECENT_CARDS, i));
            return;
        }
        if (menuOpen) {
            for (int i = 0; i < menuOptions.length; i++) out.add(a11yId(MENU_ITEMS, i));
            return;
        }
        if (sheetOpen) {
            for (int i = 0; i < others.size(); i++) out.add(a11yId(GRID, i));
            return;
        }
        for (int i = picksMode() ? 0 : TABS; i < TABS + lightButtons.size(); i++) out.add(a11yId(Z_TOP, i));
        for (int i = 0; i < Math.min(Recs.MAX_CARDS, cards.size()); i++) out.add(a11yId(Z_CARDS, i));
        if (continueMode()) for (int i = 0; i < watching.size(); i++) out.add(a11yId(Z_WATCH, i));
        for (int i = shelfFirst; i < Math.min(shelf.size(), shelfFirst + shelfVisible); i++) out.add(a11yId(Z_SHELF, i));
        for (int i = 0; i < drawerItems.size(); i++) out.add(a11yId(Z_DRAWER, i));
        if (drawerOpen && Prefs.weather()) out.add(a11yId(WIDGETS, 0));
        if (drawerOpen && Prefs.quotes() && HomeData.active().length > 0) out.add(a11yId(WIDGETS, 1));
    }

    private String a11yText(int id) {
        int group = (id - 1) / 1000, i = (id - 1) % 1000;
        switch (group) {
            case RECENT_CARDS:
                if (!recentsOpen()) return "";
                return recents.count() == 0 ? Ui.tr("Recent Apps") + ". " + recents.emptyText() : recents.spoken(i);
            case MENU_ITEMS:
                if (!menuOpen || i >= menuOptions.length) return "";
                return (i == 0 ? menuTitle + ". " : "") + menuOptions[i] + ", "
                        + Ui.trf("{i} of {n}", "i", i + 1, "n", menuOptions.length);
            case GRID:
                if (i >= others.size()) return "";
                return label(others, i) + ", " + Ui.trf("{i} of {n}", "i", i + 1, "n", others.size());
            case Z_TOP:
                if (reordering && reorderTop && i == topIndex) {
                    return Ui.trf("Moving {app}, position {n} of {total}",
                            "app", label(lightButtons, i - TABS), "n", i - TABS + 1, "total", lightButtons.size());
                }
                if (i >= TABS) return label(lightButtons, i - TABS);
                return Ui.trf("{name}, tab {i} of {n}", "name", tabs()[i], "i", i + 1, "n", TABS);
            case Z_CARDS: return i < cards.size() ? pickText(cards.get(i)) : "";
            case Z_WATCH:
                if (i >= watching.size()) return "";
                WatchNext.Item it = watching.get(i);
                String left = timeLeft(it);
                return it.title + (it.episode != null ? ", " + it.episode : "") + (left != null ? ", " + left : "")
                        + (it.app != null && !it.app.isEmpty() ? ". " + Ui.trf("App: {app}", "app", it.app) : "");
            case Z_SHELF:
                if (reordering && !reorderTop && i == shelfIndex) {
                    return Ui.trf("Moving {app}, position {n} of {total}",
                            "app", label(shelf, i), "n", i + 1, "total", shelf.size());
                }
                return label(shelf, i);
            case Z_DRAWER: return label(drawerItems, i);
            case WIDGETS: return i == 0 ? weatherText() : quotesText();
            default: return "";
        }
    }

    /**
     * Where the item is now. Items off screen (the closed drawer, the sheet's hidden rows, the top while the drawer is
     * open) get a thin strip at that edge, so TalkBack's arrows can still reach them; going there brings them in.
     */
    private boolean a11yBounds(int id, Rect out) {
        int group = (id - 1) / 1000, i = (id - 1) % 1000;
        float dy;
        switch (group) {
            case RECENT_CARDS:
                if (!recentsOpen()) return false;
                if (recents.count() == 0) recents.emptyBounds(a11yRect);
                else if (!recents.bounds(i, a11yRect)) return false;
                dy = 0;
                break;
            case MENU_ITEMS:
                if (!menuOpen || i >= menuOptions.length) return false;
                menuRow(Math.max(menuFirst, Math.min(menuFirst + MENU_ROWS - 1, i)), a11yRect);
                dy = 0;
                break;
            case GRID: {
                if (!sheetOpen || i >= others.size()) return false;
                float gridWidth = COLUMNS * GRID_W + (COLUMNS - 1) * GRID_GAP;
                float x = ((1920 - gridWidth) / 2 + (i % COLUMNS) * (GRID_W + GRID_GAP)) * k;
                float y = (GRID_TOP + (i / COLUMNS - scroll.target) * GRID_ROW) * k;
                a11yRect.set(x, y, x + GRID_W * k, y + GRID_H * k);
                dy = 0;
                break;
            }
            case Z_TOP:
                if (i >= TABS + lightButtons.size()) return false;
                a11yRect.set(topRects[i]);
                dy = (i < TABS ? heroLayer : status).getTranslationY();
                break;
            case Z_CARDS:
                if (i >= Math.min(Recs.MAX_CARDS, cards.size())) return false;
                a11yRect.set(cardRects[i]);
                dy = heroLayer.getTranslationY();
                break;
            case Z_WATCH:
                if (i >= watching.size()) return false;
                watchRect(i, a11yRect);
                dy = heroLayer.getTranslationY();
                break;
            case Z_SHELF:
                if (i >= tileRects.length) return false;
                a11yRect.set(tileRects[i]);
                dy = tiles.getTranslationY();
                break;
            case Z_DRAWER:
                if (i >= drawerRects.length) return false;
                a11yRect.set(drawerRects[i]);
                dy = drawerOpen ? 0 : h;
                break;
            case WIDGETS:
                if (!drawerOpen) return false;
                a11yRect.set(i == 0 ? weatherCard : quotesCard);
                dy = 0;
                break;
            default:
                return false;
        }
        a11yRect.offset(0, dy);
        float edge = 24 * k;
        if (a11yRect.top >= h - edge) a11yRect.set(a11yRect.left, h - edge, a11yRect.right, h);
        else if (a11yRect.bottom <= edge) a11yRect.set(a11yRect.left, 0, a11yRect.right, edge);
        a11yRect.round(out);
        return out.width() > 0 && out.height() > 0;
    }

    /** What holding OK does on an item, TalkBack offers as a long click. */
    private boolean a11yHolds(int id) {
        int group = (id - 1) / 1000, i = (id - 1) % 1000;
        if (group == RECENT_CARDS) return recentsOpen() && recents.stoppable(i);   // TalkBack's long click closes it, as ▲ does
        if (group == GRID) return canToggleShelf(i);
        if (group == Z_TOP) {
            return !reordering && !menuOpen && !sheetOpen && lightButtons.size() > 1
                    && i >= TABS && i < TABS + lightButtons.size();
        }
        if (group == Z_SHELF) {   // TalkBack's long click lifts the app, as holding OK does
            return !reordering && !menuOpen && !sheetOpen && shelf.size() > 1 && i < shelf.size()
                    && shelf.get(i).kind == HomeApps.APP && shelf.get(i).pkg != null;
        }
        return group == Z_WATCH && !menuOpen && continueMode() && i < watching.size();
    }

    private int a11yFocused() {
        if (recentsOpen()) return a11yId(RECENT_CARDS, recents.count() == 0 ? 0 : recents.focus());
        if (menuOpen) return a11yId(MENU_ITEMS, menuIndex);
        if (sheetOpen) return others.isEmpty() ? -1 : a11yId(GRID, gridIndex);
        switch (zone) {
            case Z_TOP: return a11yId(Z_TOP, topIndex);
            case Z_CARDS: return cardIndex < cards.size() ? a11yId(Z_CARDS, cardIndex) : -1;
            case Z_WATCH: return watchIndex < watching.size() ? a11yId(Z_WATCH, watchIndex) : -1;
            case Z_SHELF: return shelf.isEmpty() ? -1 : a11yId(Z_SHELF, shelfIndex);
            case Z_DRAWER: return drawerItems.isEmpty() ? -1 : a11yId(Z_DRAWER, drawerIndex);
            case WIDGETS: return a11yId(WIDGETS, widgetIndex);
            default: return -1;
        }
    }

    /** The drawer's widgets that are on (0 weather, 1 quotes), with the drawer open. */
    private List<Integer> widgets() {
        List<Integer> out = new ArrayList<>();
        if (!drawerOpen) return out;
        if (Prefs.weather()) out.add(0);
        if (Prefs.quotes() && HomeData.active().length > 0) out.add(1);
        return out;
    }

    /**
     * The background is the focused pick's, as on Netflix and Prime Video: once the focus has rested on it BG_FOLLOW_MS,
     * so a quick run along the row fades once. Its backdrop is already in memory (this tab's picks all are).
     */
    private final Runnable bgFollow = new Runnable() {
        @Override public void run() {
            if (!running || !picksMode() || cards.isEmpty()) return;
            Backdrop b = recs.backdrop(cards.get(Math.min(cardIndex, cards.size() - 1)));
            // Not built yet (updateCards shows it when it is), or already there: nothing to fade, no frame to draw
            if (b == null || b == bgTo) return;
            showBackdrop(b);
            wake();
        }
    };

    /** A spoken-feedback service (TalkBack) is on. */
    private boolean talkBack() {
        AccessibilityManager am = (AccessibilityManager) getContext().getSystemService(Context.ACCESSIBILITY_SERVICE);
        return am != null && am.isEnabled()
                && !am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN).isEmpty();
    }

    /** TalkBack moved to an item: the remote's focus goes there (opening or closing the drawer on the way). */
    private void a11yFocus(int id) {
        wake();
        int group = (id - 1) / 1000, i = (id - 1) % 1000;
        if (recentsOpen()) {
            if (group == RECENT_CARDS) recents.setFocus(i);
            recentLayer.invalidate();
            return;
        }
        if (menuOpen) {
            if (group == MENU_ITEMS && i < menuOptions.length && i != menuIndex) moveMenu(i - menuIndex);
            return;
        }
        if (group == GRID) {
            if (!sheetOpen || i >= others.size()) return;
            gridIndex = i;
            retargetGrid(false);
            gridDirty = true;
            click.move();
            return;
        }
        if (sheetOpen || reordering) return;
        switch (group) {
            case Z_DRAWER:
                if (i >= drawerItems.size()) return;
                if (!drawerOpen) openDrawer();
                drawerIndex = i;
                break;
            case WIDGETS:
                if (!widgets().contains(i)) return;
                widgetIndex = i;
                break;
            case Z_TOP:
                if (i >= TABS + lightButtons.size() || (i < TABS && !picksMode())) return;
                if (drawerOpen) closeDrawer();
                topIndex = i;
                if (i < TABS) selectTab(i);
                break;
            case Z_CARDS:
                if (i >= cards.size()) return;
                if (drawerOpen) closeDrawer();
                cardIndex = i;
                break;
            case Z_WATCH:
                if (i >= watching.size()) return;
                if (drawerOpen) closeDrawer();
                watchIndex = i;
                break;
            case Z_SHELF:
                if (i >= shelf.size()) return;
                if (drawerOpen) closeDrawer();
                shelfIndex = i;
                break;
            default:
                return;
        }
        zone = group;
        retarget(false);
        click.move();
    }

    private static String label(List<HomeApps.Item> list, int i) {
        if (i < 0 || i >= list.size() || list.get(i).label == null) return "";
        HomeApps.Item it = list.get(i);
        if (it.kind == HomeApps.HOME_ASSISTANT && it.control != null && it.control.hasOnOff()) {
            return Ui.trf("{name}, {state}", "name", it.label, "state", it.control.on() ? Ui.tr("On") : Ui.tr("Off"));
        }
        return it.label;
    }

    /** A recommendation: title, details and the app that plays it. */
    private static String pickText(Recs.Pick p) {
        if (p == null) return "";
        StringBuilder s = new StringBuilder(p.title == null ? "" : p.title);
        if (p.meta != null && !p.meta.isEmpty()) s.append(", ").append(p.meta);
        String app = Recs.serviceName(p);
        if (app != null && !app.isEmpty()) s.append(". App: ").append(app);
        return s.toString();
    }

    /** The weather card as TalkBack reads it: what it shows, in the same words and units. */
    private String weatherText() {
        StringBuilder s = new StringBuilder(Prefs.city().isEmpty() ? Ui.tr("Weather") : Prefs.city());
        HomeData.Weather wx = data.weather;
        if (Double.isNaN(wx.temp)) return s.append(". ").append(Ui.tr("No weather data right now.")).toString();
        s.append(". ").append(HomeData.degrees(wx.temp)).append(", ").append(HomeData.condition(wx.code, wx.isDay)).append(". ")
                .append(Ui.trf("High {max}, low {min}.", "max", HomeData.degrees(wx.max), "min", HomeData.degrees(wx.min)));
        if (Prefs.forecast().equals("days") && !wx.days.isEmpty()) {   // as the card: the hours until there are days
            StringBuilder list = new StringBuilder();
            for (int i = 0; i < wx.days.size() && i < 5; i++) {
                // "Monday: High 25°, low 18°; Tuesday: …": the whole day ("Sun" and "Sat" are words of their own), and
                // which number is the high (the sentence's own end dropped).
                String range = Ui.trf("High {max}, low {min}.", "max", HomeData.degrees(wx.dayMax.get(i)),
                        "min", HomeData.degrees(wx.dayMin.get(i))).replaceAll("[.。।]$", "");
                if (i > 0) list.append("; ");
                list.append(HomeData.weekdayName(wx.days.get(i))).append(": ").append(range);
            }
            s.append(' ').append(Ui.trf("Next days: {list}.", "list", list));
        } else if (!wx.hours.isEmpty()) {
            StringBuilder list = new StringBuilder();
            for (int i = 0; i < wx.hours.size() && i < 6; i++) {
                if (i > 0) list.append(", ");
                list.append(HomeData.hour(wx.hours.get(i))).append(' ').append(HomeData.degrees(wx.hourTemp.get(i)));
            }
            s.append(' ').append(Ui.trf("Next hours: {list}.", "list", list));
        }
        if (wx.sunrise != 0) s.append(' ').append(Ui.trf("talkback|Sunrise {time}", "time", Ui.time(wx.sunrise))).append('.');
        if (wx.sunset != 0) s.append(' ').append(Ui.trf("Sunset {time}", "time", Ui.time(wx.sunset))).append('.');
        return s.toString();
    }

    /** The quotes card as TalkBack reads it: each coin with its price and 24 h change. */
    private String quotesText() {
        StringBuilder s = new StringBuilder(Ui.tr("Crypto"));
        String stale = HomeData.staleness(data.pricesAt, 5 * 60_000L);
        s.append(", ").append(stale.isEmpty() ? Ui.tr("24h change") : Ui.trf("quotes|{ago}", "ago", stale)).append('.');
        for (int i : HomeData.active()) {
            s.append(' ').append(HomeData.coinName(i)).append(' ').append(HomeData.brl(data.prices[i]));
            if (!Double.isNaN(data.changes[i])) s.append(", ").append(HomeData.change(data.changes[i]));
            s.append('.');
        }
        return s.toString();
    }

    // MARK: - Light design: title, tabs, cards and icon-only buttons

    private void layoutLight() {
        if (lTab == null) return;
        // Text tabs; the focus pill extends 26 px past the text (the first tab's text starts at the margin).
        float pad = 26 * k, tabTop = L_TABBAR_TOP * k, tabBottom = (L_TABBAR_TOP + L_TABBAR_H) * k;
        float x = MARGIN * k - pad;
        for (int i = 0; i < TABS; i++) {
            float tw = Math.max(lTabOn.measureText(tabs()[i]), lTab.measureText(tabs()[i]));
            topRects[i].set(x, tabTop, x + tw + 2 * pad, tabBottom);
            snap(topRects[i]);
            x = topRects[i].right + 4 * k;
        }
        float b = L_BUTTON * k, right = CONTENT_R * k, cy = L_BUTTON_CY * k;
        for (int i = lightButtons.size() - 1; i >= 0; i--) {
            topRects[TABS + i].set(right - b, cy - b / 2, right, cy + b / 2);
            right -= b + L_BUTTON_GAP * k;
        }
        float top = L_CARDS_TOP * k, ch = L_CARD_H * k, g = L_CARD_GAP * k, left = MARGIN * k, tall = L_TALL_W * k;
        for (HomeApps.Item it : lightButtons) {
            Symbols.warm(getContext(), it.symbol, 27 * k);
            Symbols.warm(getContext(), it.symbol, 27 * k * 1.1f);
        }
        if (Prefs.statusIcons()) {   // at the sizes drawStatusIcon uses: drawing never scales a 150 px PNG down to 25
            for (String name : STATUS_SYMBOLS) {
                Symbols.warm(getContext(), name, Symbols.pointSizeForHeight(getContext(), name, L_STATUS * k * statusScale(name)));
            }
        }
        Symbols.warmWeather(getContext(), 40 * k);
        heroDirty = statusDirty = true;
        layoutCards();
    }

    /** The cards side by side: the one at cardIndex wide, the others tall, sliding as `cardOpen` moves. */
    private void layoutCards() {
        float top = L_CARDS_TOP * k, ch = L_CARD_H * k, g = L_CARD_GAP * k, tall = L_TALL_W * k;
        float wide = (CONTENT_R - MARGIN) * k - 2 * tall - 2 * g, x = MARGIN * k - cardScroll.value * (tall + g);
        for (int i = 0; i < Recs.MAX_CARDS; i++) {
            float w = Math.max(tall * 0.5f, tall + (wide - tall) * cardOpen[i].value);
            cardRects[i].set(x, top, x + w, top + ch);
            snap(cardRects[i]);
            x += w + g;
        }
    }

    /** The three cards of the current tab (Explore, Movies, Shows) and the background taken from the focused one. */
    private void updateCards() {
        cardSlots = Prefs.cards();
        if (!picksMode()) {
            // No picks on screen: no cards, and the plain gradient behind, or with the clock your photo if there is one.
            if (!cards.isEmpty()) cards = new ArrayList<>();
            boolean own = clockMode() && Photos.on(getContext());
            Backdrop b = own ? Photos.backdrop(getContext(), ownReady) : null;
            if (b != null || !own) showBackdrop(b);
            heroDirty = true;
            return;
        }
        List<Recs.Pick> list = recs.now(TAB_KIND[tab]);
        if (!samePicks(list, cards)) {
            cards = list;
            cardIndex = Math.min(cardIndex, Math.max(0, list.size() - 1));
            if (zone == Z_CARDS && list.isEmpty()) zone = Z_SHELF;
            retarget(false);   // the wide card and the scroll follow the clamped index, whatever has the focus
        }
        // This tab's cards, then the first three of the others (what shows at first): switching tabs is quick, and
        // the images stay under Recs's cap in memory.
        for (Recs.Pick p : list) recs.backdrop(p);
        for (int t = 0; t < TAB_KIND.length; t++) {
            if (t == tab) continue;
            List<Recs.Pick> other = recs.now(TAB_KIND[t]);
            for (int i = 0; i < Math.min(3, other.size()); i++) recs.backdrop(other.get(i));
        }
        // Picks bring their own background; without them (no TMDB key), your photo if there is one.
        boolean own = !picksOn() && Photos.on(getContext());
        Backdrop b = own ? Photos.backdrop(getContext(), ownReady)
                : cards.isEmpty() ? null : recs.backdrop(cards.get(Math.min(cardIndex, cards.size() - 1)));
        if (b != null || (cards.isEmpty() && !own)) showBackdrop(b);
        heroDirty = true;
        spoken.focusMoved();    // new picks under the focused card
    }

    /** Your photo's background is ready (or new photos came in): draw it. */
    private final Runnable ownReady = () -> {
        if (running) updatePicks();
    };

    // MARK: - Continue watching (Settings > Top of the screen)

    /** Picks need a TMDB key: without one, "picks" shows the clock, like "nothing". */
    private boolean picksMode() {
        return topMode.equals(Prefs.TOP_PICKS) && picksOn();
    }

    /** The clock, the date and the weather: nothing at the top, or picks without a TMDB key. */
    private boolean clockMode() {
        return !picksMode() && !continueMode();
    }

    private boolean continueMode() {
        return topMode.equals(Prefs.TOP_CONTINUE);
    }

    /** What the top shows now (from reload, off the main thread) and, for Continue Watching, its list. */
    private void setTopContent(String mode, List<WatchNext.Item> list, boolean allowed) {
        if (!hiddenNow.isEmpty()) {
            List<WatchNext.Item> shown = new ArrayList<>(list.size());
            for (WatchNext.Item it : list) if (!hiddenNow.contains(WatchNext.hideKey(it))) shown.add(it);
            list = shown;
        }
        boolean modeChanged = !mode.equals(topMode);
        boolean listChanged = !sameWatching(list, watching);
        // The permission (granted or taken back) and the first read change what an empty row says: redraw for those.
        boolean textChanged = allowed != watchAllowed || !watchLoaded && mode.equals(Prefs.TOP_CONTINUE);
        watchAllowed = allowed;
        if (mode.equals(Prefs.TOP_CONTINUE)) watchLoaded = true;
        if (!modeChanged && !listChanged) {
            if (textChanged) heroDirty = true;
            return;
        }
        topMode = mode;
        if (modeChanged) closeMenu(false);
        watching = list;
        watchTitles = null;
        watchIndex = Math.min(watchIndex, Math.max(0, list.size() - 1));
        boolean lost = zone == Z_WATCH && list.isEmpty() || !picksMode() && (zone == Z_CARDS || zone == Z_TOP && topIndex < TABS);
        if (modeChanged || lost) zone = Z_SHELF;
        if (modeChanged) {
            updateCards();
            if (bgTo == null && bgFadeAt == 0) neutralGlass();   // the plain background depends on the mode too
            sky.invalidate();   // the background's gradient depends on the mode
        }
        retarget(modeChanged);
        heroDirty = true;
    }

    private static boolean sameWatching(List<WatchNext.Item> a, List<WatchNext.Item> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            WatchNext.Item x = a.get(i), y = b.get(i);
            // The episode and the link too: "S2 E6" becoming "S2 E7" keeps the title, often the picture and a 0 position.
            if (!x.pkg.equals(y.pkg) || !x.title.equals(y.title) || x.position != y.position || x.duration != y.duration
                    || !java.util.Objects.equals(x.episode, y.episode) || !java.util.Objects.equals(x.intent, y.intent)
                    || !java.util.Objects.equals(x.picture(), y.picture())) return false;
        }
        return true;
    }

    /** Card i's place on screen (without its focus growth), scrolled with the row. */
    private void watchRect(int i, RectF out) {
        float step = (WatchArt.W + WATCH_GAP) * k;
        float x = MARGIN * k + i * step - watchScroll.value * step, y = L_CARDS_TOP * k;
        out.set(x, y, x + WatchArt.W * k, y + WatchArt.H * k);
    }

    /** Each card's title and details line ("Netflix · S2 E5 · 23 min left"), cut to the card's width once per list. */
    private void prepareWatchTexts() {
        int n = watching.size();
        watchTitles = new String[n];
        watchMetas = new String[n];
        TextPaint tp = new TextPaint(lCardTitle), mp = new TextPaint(lCardMeta);
        float width = WatchArt.W * k;
        for (int i = 0; i < n; i++) {
            WatchNext.Item it = watching.get(i);
            watchTitles[i] = TextUtils.ellipsize(it.title, tp, width, TextUtils.TruncateAt.END).toString();
            StringBuilder meta = new StringBuilder(it.app == null ? "" : it.app);
            if (it.episode != null) meta.append(meta.length() > 0 ? " · " : "").append(it.episode);
            String left = timeLeft(it);
            if (left != null) meta.append(meta.length() > 0 ? " · " : "").append(left);
            watchMetas[i] = TextUtils.ellipsize(meta.toString(), mp, width, TextUtils.TruncateAt.END).toString();
        }
        watchTextsK = k;
        watchTextsGen = Ui.generation;
    }

    private static String timeLeft(WatchNext.Item it) {
        if (it.progress() < 0) return null;
        long min = Math.max(1, (it.duration - it.position) / 60_000);
        return min >= 60 ? Ui.trf("{h} h {m} min left", "h", min / 60, "m", min % 60) : Ui.trf("{n} min left", "n", min);
    }

    private void drawWatchRow(Canvas c) {
        if (watching.isEmpty()) {
            if (!watchLoaded) return;   // not read yet: saying "nothing" now could be wrong
            String text = watchAllowed ? Ui.tr("Nothing half-watched in your apps.")
                    : Ui.tr("Missing permission: pick Continue Watching again in Home Settings.");
            c.drawText(text, MARGIN * k, (L_CARDS_TOP + 60) * k, lCardMeta);
            return;
        }
        if (watchTitles == null || watchTextsK != k || watchTextsGen != Ui.generation) prepareWatchTexts();
        int top = -1;
        for (int i = 0; i < watching.size(); i++) if (watchFocus[i].value > 0.02f && (top < 0 || watchFocus[i].value > watchFocus[top].value)) top = i;
        // Cards scrolled past the left margin slide out under this edge instead of leaving a sliver there (the first
        // card's focus growth and shadow still fit).
        c.save();
        c.clipRect(watchLeftEdge(), 0, w, h);
        for (int i = 0; i < watching.size(); i++) if (i != top) drawWatchCard(c, i);
        if (top >= 0) drawWatchCard(c, top);
        c.restore();
    }

    private float watchLeftEdge() {
        return (MARGIN - 32) * k;
    }

    /** `ink`, or as much nearer black (light backgrounds) or white (dark ones) as it takes for 4.5:1 on `bg`. */
    private static int readable(int ink, int bg) {
        float lb = luminance(bg);
        int target = lb > 0.18f ? 0xFF000000 : 0xFFFFFFFF;   // either one reaches 4.5:1 on its side of 0.18
        for (int i = 0; i < 10; i++) {
            int c = blend(ink, target, i / 10f);
            float lc = luminance(blend(bg, c | 0xFF000000, (c >>> 24) / 255f));
            if ((Math.max(lb, lc) + 0.05f) / (Math.min(lb, lc) + 0.05f) >= 4.5f) return c;
        }
        return target;
    }

    /** Relative luminance (WCAG) of an opaque colour. */
    private static float luminance(int c) {
        return 0.2126f * linear((c >> 16) & 255) + 0.7152f * linear((c >> 8) & 255) + 0.0722f * linear(c & 255);
    }

    private static float linear(int v) {
        float x = v / 255f;
        return x <= 0.04045f ? x / 12.92f : (float) Math.pow((x + 0.055f) / 1.055f, 2.4);
    }

    /** Like a pick's card (same focus, shadow, sheen and rim), with the progress bar on the picture. */
    private void drawWatchCard(Canvas c, int i) {
        watchRect(i, cell);
        if (cell.left > w || cell.right <= watchLeftEdge()) return;   // scrolled off screen
        WatchNext.Item it = watching.get(i);
        float v = watchFocus[i].value, f = Ui.clamp(v), s = 1 + 0.05f * v;
        float bw = cell.width(), bh = cell.height(), r0 = 18 * k, r = r0 * s;
        float cx = cell.centerX(), cy = cell.centerY() - 6 * k * v, textLeft = cell.left, textTop = cell.bottom;
        c.save();
        c.translate(cx, cy);
        c.scale(s, s);
        tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
        tmp.offset(0, (10 + 14 * f) * k);
        shadowDeep.setColor(Ui.alpha(0xFF000000, tone(0.14f, 0.32f) + tone(0.2f, 0.28f) * f));
        shadows.draw(c, tmp, r0, DEEP_BLUR * k, shadowDeep);
        c.restore();
        cell.set(cx - bw * s / 2, cy - bh * s / 2, cx + bw * s / 2, cy + bh * s / 2);
        Bitmap img = watchArt.get(it.pictureUri, it.pictureKey, it.bannerKey, it.pkg);
        if (img != null) {
            roundImage(c, img, watchArt.shader(img), cell, r);
        } else {
            fill.setShader(null);
            fill.setColor(tone(0xFFDADADF, 0xFF2C2C2E));
            c.drawRoundRect(cell, r, r, fill);
        }
        float progress = it.progress();
        if (progress >= 0) {
            float inset = 16 * k * s, bar = 6 * k * s, bottom = cell.bottom - inset;
            fill.setShader(null);
            fill.setColor(0x73000000);
            tmp.set(cell.left + inset, bottom - bar, cell.right - inset, bottom);
            c.drawRoundRect(tmp, bar / 2, bar / 2, fill);
            fill.setColor(0xF2FFFFFF);
            tmp.right = tmp.left + Math.max(bar, tmp.width() * progress);
            c.drawRoundRect(tmp, bar / 2, bar / 2, fill);
        }
        if (f > 0.01f) {
            // Drawn at the card's resting size, scaled with it: the gradients are made once, not on every frame.
            if (watchSheen == null || watchShaderW != bw) {
                watchSheen = new LinearGradient(-bw / 2, -bh / 2, 0, bh / 2, 0x38FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
                watchRim = new LinearGradient(0, -bh / 2, 0, bh / 2, 0xE6FFFFFF, 0x59FFFFFF, Shader.TileMode.CLAMP);
                watchShaderW = bw;
            }
            int alpha = Math.round(255 * f);
            c.save();
            c.translate(cx, cy);
            c.scale(s, s);
            tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
            sheen.setShader(watchSheen);
            sheen.setAlpha(alpha);
            c.drawRoundRect(tmp, r0, r0, sheen);
            sheen.setAlpha(255);
            rim.setShader(watchRim);
            rim.setAlpha(alpha);
            rim.setStrokeWidth(2.5f * k / s);
            c.drawRoundRect(tmp, r0, r0, rim);
            rim.setStrokeWidth(2.5f * k);
            rim.setAlpha(255);
            c.restore();
        }
        c.drawText(watchTitles[i], textLeft, textTop + 46 * k, lCardTitle);
        if (!watchMetas[i].isEmpty()) c.drawText(watchMetas[i], textLeft, textTop + 80 * k, lCardMeta);
    }

    /** Resumes it where you left it (the app's own link); if that link can't be used, the app itself. */
    private void openWatching(WatchNext.Item it) {
        Intent link = it.intent == null ? null : linkIntent(it.intent, it.pkg);
        if (link != null && link.resolveActivity(activity.getPackageManager()) != null) {
            try {
                activity.startActivity(link.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                Recent.note(activity, it.pkg);   // the shelf's "Last opened first" counts it too
                return;
            } catch (ActivityNotFoundException | SecurityException e) {
                AppLog.w("continue watching link: " + e.getMessage());
            }
        }
        if (!openApp(it)) showToast(Ui.trf("Couldn't open {app}.", "app", appName(it)));
    }

    /**
     * Another app wrote this link (#94's linkIntent, by @GizmoH2o): it only ever opens that app, never ours or a third
     * one, with no selector and no permissions handed along. Null if it can't be used.
     */
    private static Intent linkIntent(String uri, String pkg) {
        if (HomeMode.PKG.equals(pkg)) return null;
        Intent intent;
        try {
            intent = uri.startsWith("intent:") ? Intent.parseUri(uri, Intent.URI_INTENT_SCHEME)
                    : new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri));
        } catch (java.net.URISyntaxException | RuntimeException e) {   // a bad launchFlags= throws NumberFormatException
            AppLog.w("continue watching link: " + e.getMessage());
            return null;
        }
        if (intent.getComponent() != null && !intent.getComponent().getPackageName().equals(pkg)) return null;
        intent.setSelector(null);
        intent.setPackage(pkg);
        intent.setFlags(intent.getFlags() & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION));
        return intent;
    }

    /** The item's app by name, for a toast (its package if the name is unknown). */
    private static String appName(WatchNext.Item it) {
        return it.app != null && !it.app.isEmpty() ? it.app : it.pkg;
    }

    /** The item's app, from its start (guarded like HomeApps.open: a missing or refusing app shows a toast). */
    private boolean openApp(WatchNext.Item it) {
        Intent launch = HomeApps.launchIntent(activity.getPackageManager(), it.pkg);
        if (launch == null) return false;
        try {
            activity.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Recent.note(activity, it.pkg);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            AppLog.w("couldn't open " + it.pkg + ": " + e.getMessage());
            return false;
        }
    }

    // MARK: - Continue Watching: the menu of a held card

    private boolean canHold() {
        return zone == Z_WATCH && !sheetOpen && !drawerOpen && continueMode() && watchIndex < watching.size();
    }

    /** The focused card's menu (held OK, or TalkBack's long click). */
    private void showMenu() {
        if (menuOpen || !canHold() || menuTitlePaint == null) return;
        menuItem = watching.get(watchIndex);
        menuApp = null;
        menuRed = 0;
        plainMenu();
        float width = (MENU_W - 2 * MENU_PAD) * k;
        String title = menuItem.title + (menuItem.episode != null ? " · " + menuItem.episode : "");
        menuTitle = TextUtils.ellipsize(title, new TextPaint(menuTitlePaint), width, TextUtils.TruncateAt.END).toString();
        menuSub = menuItem.app == null ? "" : TextUtils.ellipsize(menuItem.app, new TextPaint(menuSubPaint), width,
                TextUtils.TruncateAt.END).toString();
        menuOptions = new String[3];
        menuOptions[0] = Ui.tr("Hide from Continue Watching");
        menuOptions[1] = Ui.tr("Open the app");
        menuOptions[2] = Ui.tr("Cancel");
        layoutMenu();
        menuOpen = true;
        menuIndex = 0;
        menuPick.snap(0);
        menu.target = 1;
        menuLayer.setVisibility(VISIBLE);
        menuLayer.invalidate();
        wake();
        click.open();
        spoken.focusMoved();
    }

    /** The panel, centered on the screen: title, the app's name (if known) and the three options. */
    private void layoutMenu() {
        float rows = (MENU_PAD + 34 + (menuSub.isEmpty() ? 0 : 38) + 32 + (Math.min(MENU_ROWS, menuOptions.length) - 1) * MENU_STEP + MENU_ROW
                + MENU_INSET) * k;
        float left = (w - MENU_W * k) / 2, top = (h - rows) / 2;
        menuPanel.set(left, top, left + MENU_W * k, top + rows);
        menuOptionsTop = top + (MENU_PAD + 34 + (menuSub.isEmpty() ? 0 : 38) + 32) * k;
    }

    private void menuRow(int i, RectF out) {
        float y = menuOptionsTop + (i - menuFirst) * MENU_STEP * k;
        out.set(menuPanel.left + MENU_INSET * k, y, menuPanel.right - MENU_INSET * k, y + MENU_ROW * k);
    }

    private void closeMenu(boolean snap) {
        if (!menuOpen && !snap) return;
        boolean was = menuOpen;
        menuOpen = false;
        menu.target = 0;
        if (snap) {
            menu.snap(0);
            menuLayer.setVisibility(INVISIBLE);
        }
        menuLayer.invalidate();
        wake();
        if (was) spoken.focusMoved();
    }

    private boolean menuKey(KeyEvent e) {
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (down) moveMenu(-1);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down) moveMenu(1);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (down) {
                    if (e.getRepeatCount() == 0) okDown = true;
                } else {
                    if (okDown && !e.isCanceled() && spoken.keyClick()) pickMenu();
                    okDown = false;
                }
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (down) {
                    if (e.getRepeatCount() == 0) backDown = true;
                } else {
                    if (backDown && !e.isCanceled()) {
                        boolean list = menuFilter > 1;   // from the leagues or the teams, back to the filter's first menu
                        closeMenu(false);
                        if (list) showGamesFilter(menuFilter - 2);
                        click.move();
                    }
                    backDown = false;
                }
                return true;
            default:
                return false;
        }
    }

    private void moveMenu(int d) {
        int next = Math.max(0, Math.min(menuOptions.length - 1, menuIndex + d));
        if (next == menuIndex) return;
        menuIndex = next;
        menuPick.target = next;
        if (showMenuRow()) menuPick.snap(next);   // the list moved under the pill: it stays on its row
        menuLayer.invalidate();
        wake();
        click.move();
        spoken.focusMoved();
    }

    private void pickMenu() {
        WatchNext.Item it = menuItem;
        HomeApps.Item app = menuApp;
        int choice = menuIndex;
        if (menuFilter != 0) {
            pickGamesFilter(choice);   // marking keeps the menu open
            return;
        }
        closeMenu(false);
        if (app != null) {
            pickAppMenu(app, choice);
            return;
        }
        if (it == null) return;
        if (choice == 0) {
            click.open();
            hideWatching(it);
        } else if (choice == 1) {
            click.open();
            if (openApp(it)) return;
            showToast(Ui.trf("Couldn't open {app}.", "app", appName(it)));
        } else {
            click.move();
        }
    }

    // MARK: - This fork: the games panel's filter (OK on its button): leagues, teams and Formula 1, as many as wanted, or everything

    private void plainMenu() {
        menuFilter = 0;
        menuFirst = 0;
        menuChecked.clear();
    }

    /** Scrolls the menu's list until the option in focus is in view. True if it moved. */
    private boolean showMenuRow() {
        int was = menuFirst, last = Math.max(0, menuOptions.length - MENU_ROWS);
        menuFirst = Math.max(0, Math.min(last, Math.max(menuIndex - MENU_ROWS + 1, Math.min(menuFirst, menuIndex))));
        return menuFirst != was;
    }

    private void openFilterMenu(int which, String title, String[] options, int index) {
        if (menuOpen || menuTitlePaint == null) return;
        menuItem = null;
        menuApp = null;
        menuRed = -1;
        menuFilter = which;
        menuTitle = title;
        menuSub = which == 1 ? "" : fit(Ui.tr("games|OK marks and unmarks. Back when you're done."), menuSubPaint, (MENU_W - 2 * MENU_PAD) * k);
        menuOptions = options;
        float room = (MENU_W - 2 * MENU_INSET - 28 - 80) * k;
        for (int i = 0; i < options.length; i++) options[i] = fit(options[i], menuOptionPaint, room);
        checkFilterMenu();
        menuIndex = index;
        // The first one in use in the middle of the list, not at its edge.
        menuFirst = Math.max(0, Math.min(Math.max(0, options.length - MENU_ROWS), index - MENU_ROWS / 2));
        layoutMenu();
        menuOpen = true;
        menuPick.snap(index);
        menu.target = 1;
        menuLayer.setVisibility(VISIBLE);
        menuLayer.invalidate();
        wake();
        click.open();
        spoken.focusMoved();
    }

    /** The check marks of the filter's menu that is open, from what is picked now. */
    private void checkFilterMenu() {
        menuChecked.clear();
        Set<String> leagues = games.leagues(), teams = games.teamIds();
        if (menuFilter == 1) {
            if (leagues.contains(Games.F1)) menuChecked.add(2);
            return;
        }
        List<String> all = menuFilter == 2 ? Games.leagueNames() : new ArrayList<>(Games.teams().values());
        for (int i = 0; i < all.size(); i++) if ((menuFilter == 2 ? leagues : teams).contains(all.get(i))) menuChecked.add(i + 1);
        if (menuChecked.isEmpty()) menuChecked.add(0);   // "All"
    }

    /** The filter's first menu, the focus on one of its rows. */
    private void showGamesFilter(int index) {
        List<String> leagues = new ArrayList<>(), teams = new ArrayList<>();
        Set<String> onLeagues = games.leagues(), onTeams = games.teamIds();
        for (String l : Games.leagueNames()) if (onLeagues.contains(l)) leagues.add(l);
        for (java.util.Map.Entry<String, String> t : Games.teams().entrySet()) if (onTeams.contains(t.getValue())) teams.add(t.getKey());
        openFilterMenu(1, Ui.tr("games|Filter games"), new String[] {
                pickedLine("games|League: {name}", leagues), pickedLine("games|Team: {name}", teams),
                Games.F1, Ui.tr("games|Show all games")}, index);
    }

    /** "Campeonato (futebol): Carioca, Libertadores", or how many when their names don't fit. */
    private String pickedLine(String text, List<String> names) {
        if (names.isEmpty()) return Ui.trf(text, "name", Ui.tr("games|all"));
        String line = Ui.trf(text, "name", TextUtils.join(", ", names));
        if (names.size() == 1 || menuOptionPaint.measureText(line) <= (MENU_W - 2 * MENU_INSET - 28 - 80) * k) return line;
        return Ui.trf(text, "name", Ui.trf("games|{n} picked", "n", names.size()));
    }

    private void pickGamesFilter(int choice) {
        Set<String> leagues = games.leagues(), teams = games.teamIds();
        if (menuFilter == 1 && choice < 2) {   // to the list of leagues or teams, on the first one picked
            boolean league = choice == 0;
            List<String> names = new ArrayList<>(league ? Games.leagueNames() : Games.teams().keySet());
            List<String> ids = league ? names : new ArrayList<>(Games.teams().values());
            int first = 0;
            for (int i = ids.size() - 1; i >= 0; i--) if ((league ? leagues : teams).contains(ids.get(i))) first = i + 1;
            List<String> rows = new ArrayList<>(names);
            rows.add(0, Ui.tr(league ? "games|All leagues" : "games|All teams"));
            closeMenu(false);
            openFilterMenu(league ? 2 : 3, Ui.tr(league ? "games|League" : "games|Team"), rows.toArray(new String[0]), first);
            return;
        }
        if (menuFilter == 1 && choice == 3) {   // everything
            closeMenu(false);
            filterGames(new HashSet<>(), new HashSet<>());
            return;
        }
        if (menuFilter == 1) {
            toggle(leagues, Games.F1);
        } else if (menuFilter == 2) {
            if (choice == 0) leagues.retainAll(java.util.Collections.singleton(Games.F1));   // all of football's
            else toggle(leagues, Games.leagueNames().get(choice - 1));
        } else {
            if (choice == 0) teams.clear();
            else toggle(teams, new ArrayList<>(Games.teams().values()).get(choice - 1));
        }
        filterGames(leagues, teams);
        checkFilterMenu();
        menuLayer.invalidate();
        wake();
    }

    private static void toggle(Set<String> set, String value) {
        if (!set.remove(value)) set.add(value);
    }

    private void filterGames(Set<String> leagues, Set<String> teams) {
        click.open();
        gScroll = 0;
        gLoading = true;
        games.filter(getContext(), leagues, teams, () -> post(HomeView.this::gamesChanged));
        gamesChanged();
    }

    // MARK: - This fork: holding OK on an app in All Apps opens its menu

    /** On the shelf means shown there: installed and within the limit, as in Settings > Shelf (and toggleShelf). */
    private static boolean onShelf(Context c, String pkg) {
        PackageManager pm = c.getPackageManager();
        int max = HomeApps.maxShelf(c), shown = 0;
        for (String p : HomeApps.shelfPackages(c)) {
            if (shown >= max) break;
            if (HomeApps.launchIntent(pm, p) == null) continue;
            shown++;
            if (p.equals(pkg)) return true;
        }
        return false;
    }

    private void showAppMenu() {
        if (menuOpen || !canToggleShelf(gridIndex) || menuTitlePaint == null) return;
        HomeApps.Item it = others.get(gridIndex);
        menuFromShelf = false;
        openAppMenu(it, new int[] {onShelf(getContext(), it.pkg) ? ACT_OFF_SHELF : ACT_SHELF,
                it.hidden ? ACT_UNHIDE : ACT_HIDE, ACT_UNINSTALL, ACT_CANCEL});
    }

    /** An app on the shelf (not a top button): held OK opens its menu (move it, take it off, uninstall). */
    private boolean canShelfMenu() {
        if (sheetOpen || menuOpen || zone != Z_SHELF || shelfIndex >= shelf.size()) return false;
        HomeApps.Item it = shelf.get(shelfIndex);
        return it.kind == HomeApps.APP && it.pkg != null;
    }

    private void showShelfMenu() {
        if (menuOpen || !canShelfMenu() || menuTitlePaint == null) return;
        menuFromShelf = true;
        openAppMenu(shelf.get(shelfIndex), canReorder()
                ? new int[] {ACT_MOVE, ACT_OFF_SHELF, ACT_UNINSTALL, ACT_CANCEL}
                : new int[] {ACT_OFF_SHELF, ACT_UNINSTALL, ACT_CANCEL});
    }

    private void openAppMenu(HomeApps.Item it, int[] acts) {
        menuApp = it;
        menuItem = null;
        plainMenu();
        menuActs = acts;
        menuOptions = new String[acts.length];
        for (int i = 0; i < acts.length; i++) {
            switch (acts[i]) {
                case ACT_MOVE: menuOptions[i] = Ui.tr("Move"); break;
                case ACT_SHELF: menuOptions[i] = Ui.tr("Put on the shelf"); break;
                case ACT_OFF_SHELF: menuOptions[i] = Ui.tr("Take off the shelf"); break;
                case ACT_HIDE: menuOptions[i] = Ui.tr("Hide"); break;
                case ACT_UNHIDE: menuOptions[i] = Ui.tr("Show again"); break;
                case ACT_UNINSTALL: menuOptions[i] = Ui.tr("Uninstall"); menuRed = i; break;
                default: menuOptions[i] = Ui.tr("Cancel");
            }
        }
        float width = (MENU_W - 2 * MENU_PAD) * k;
        menuTitle = TextUtils.ellipsize(it.label, new TextPaint(menuTitlePaint), width, TextUtils.TruncateAt.END).toString();
        menuSub = TextUtils.ellipsize(it.pkg, new TextPaint(menuSubPaint), width, TextUtils.TruncateAt.END).toString();
        layoutMenu();
        menuOpen = true;
        menuIndex = 0;
        menuPick.snap(0);
        menu.target = 1;
        menuLayer.setVisibility(VISIBLE);
        menuLayer.invalidate();
        wake();
        click.open();
        spoken.focusMoved();
    }

    private void pickAppMenu(HomeApps.Item app, int choice) {
        int act = choice < menuActs.length ? menuActs[choice] : ACT_CANCEL;
        if (act == ACT_MOVE) {
            if (canReorder() && shelf.get(shelfIndex) == app) startReorder();
        } else if ((act == ACT_SHELF || act == ACT_OFF_SHELF) && !menuFromShelf) {
            if (gridIndex < others.size() && others.get(gridIndex) == app) toggleShelf();
        } else if (act == ACT_OFF_SHELF) {
            takeOffShelf(app);
        } else if (act == ACT_HIDE || act == ACT_UNHIDE) {
            setHidden(app, act == ACT_HIDE);
        } else if (act == ACT_UNINSTALL) {
            uninstall(app);
        } else {
            click.move();
        }
    }

    /** Hides the app from All Apps (or shows it again) and reads the grid anew at once, the focus where it was. */
    private void setHidden(HomeApps.Item app, boolean hide) {
        Set<String> hidden = Prefs.appsHidden();
        if (hide) hidden.add(app.pkg); else hidden.remove(app.pkg);
        Prefs.setAppsHidden(hidden);
        click.open();
        String name = app.hidden && app.label.contains(" · ") ? app.label.substring(0, app.label.lastIndexOf(" · ")) : app.label;
        showToast(hide ? Ui.trf("Hidden: {app}. \"Hidden apps\", at the end of the list, shows it again.", "app", name)
                : Ui.trf("Shown again: {app}", "app", name));
        refreshGrid();
    }

    private void refreshGrid() {
        final Context c = getContext().getApplicationContext();
        LOADER.execute(() -> {
            final List<HomeApps.Item> o = HomeApps.others(c);
            handler.post(() -> {
                if (sheetOpen) setOthers(o);
                spoken.focusMoved();
            });
        });
    }

    private void takeOffShelf(HomeApps.Item app) {
        final Context c = getContext().getApplicationContext();
        click.open();
        LOADER.execute(() -> {
            List<String> list = new ArrayList<>(HomeApps.shelfPackages(c));
            list.remove(app.pkg);
            Prefs.setShelf(list);
            handler.post(() -> {
                showToast(Ui.trf("Removed from the shelf: {app}", "app", app.label));
                reload();
            });
        });
    }

    /** The system's own dialog asks first; back from it, All Apps opens again (read anew, without the app if it went). */
    private void uninstall(HomeApps.Item app) {
        Context c = getContext();
        if (app.pkg.equals(c.getPackageName())) {
            showToast(Ui.tr("Free My TV can't uninstall itself from here."));
            return;
        }
        try {
            android.content.pm.ApplicationInfo ai = c.getPackageManager().getApplicationInfo(app.pkg, 0);
            if ((ai.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                    && (ai.flags & android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0) {
                showToast(Ui.trf("{app} is part of the system: it can't be uninstalled.", "app", app.label));
                return;
            }
        } catch (PackageManager.NameNotFoundException e) {
            return;
        }
        click.open();
        try {
            Intent i = new Intent(Intent.ACTION_DELETE, android.net.Uri.parse("package:" + app.pkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            allAppsOnResume = !menuFromShelf;
        } catch (RuntimeException e) {
            AppLog.w("uninstall: " + e);
            showToast(Ui.trf("Couldn't uninstall {app}.", "app", app.label));
        }
    }

    /** Remembered (Settings > Home Settings shows it again) and taken off the row now; the focus stays in place. */
    private void hideWatching(WatchNext.Item it) {
        String key = WatchNext.hideKey(it);
        Set<String> hidden = Prefs.watchHidden();
        hidden.add(key);
        Prefs.setWatchHidden(hidden);
        hiddenNow.add(key);
        List<WatchNext.Item> list = new ArrayList<>(watching.size());
        for (WatchNext.Item x : watching) if (!key.equals(WatchNext.hideKey(x))) list.add(x);
        watching = list;
        watchTitles = null;
        watchIndex = Math.min(watchIndex, Math.max(0, list.size() - 1));
        if (list.isEmpty() && zone == Z_WATCH) zone = Z_SHELF;
        retarget(false);
        heroDirty = true;
        showToast(Ui.tr("Hidden. Settings > Home Settings shows them again."));
    }

    /** Only while it shows (its layer is invisible otherwise); texts were cut to size when it opened. */
    private void drawMenu(Canvas c) {
        float v = menu.value, a = Ui.clamp(v);
        if (a <= 0.004f) return;
        fill.setShader(null);
        fill.setColor(Ui.alpha(tone(0x38000000, 0x80000000), a));
        c.drawRect(screen, fill);
        float s = 0.92f + 0.08f * v, r = MENU_R * k;
        c.save();
        c.scale(s, s, menuPanel.centerX(), menuPanel.centerY());
        tmp.set(menuPanel);
        tmp.offset(0, 18 * k);
        shadowDeep.setColor(Ui.alpha(0xFF000000, tone(0.22f, 0.5f) * a));
        shadows.draw(c, tmp, r, DEEP_BLUR * k, shadowDeep);
        fill.setColor(Ui.alpha(tone(0xFFFFFFFF, 0xFF2C2C2E), a));
        c.drawRoundRect(menuPanel, r, r, fill);
        border.setColor(Ui.alpha(tone(0x14000000, 0x1FFFFFFF), a));
        c.drawRoundRect(menuPanel, r, r, border);
        float x = menuPanel.left + MENU_PAD * k, y = menuPanel.top + (MENU_PAD + 34) * k;
        menuTitlePaint.setColor(Ui.alpha(tone(L_INK, WHITE), a));
        c.drawText(menuTitle, x, y, menuTitlePaint);
        if (!menuSub.isEmpty()) {
            menuSubPaint.setColor(Ui.alpha(tone(L_DIM, 0xFF98989D), a));
            c.drawText(menuSub, x, y + 38 * k, menuSubPaint);
        }
        // The focus pill slides between the options.
        float rowR = (MENU_R - MENU_INSET) * k, pick = menuPick.value;
        menuRow(0, tmp);
        tmp.offset(0, Math.max(menuFirst, Math.min(menuFirst + MENU_ROWS - 1, pick)) * MENU_STEP * k);
        fill.setColor(Ui.alpha(tone(L_INK, WHITE), a));
        c.drawRoundRect(tmp, rowR, rowR, fill);
        int ink = tone(L_INK, WHITE), onPill = tone(WHITE, L_INK);
        for (int i = menuFirst; i < Math.min(menuOptions.length, menuFirst + MENU_ROWS); i++) {
            menuRow(i, tmp);
            float f = Ui.clamp(1 - Math.abs(pick - i));
            int base = i == menuRed ? tone(0xFFD70015, 0xFFFF6961) : ink;   // the destructive one: red
            menuOptionPaint.setColor(Ui.alpha(blend(base, onPill, f), a));
            c.drawText(menuOptions[i], tmp.left + 28 * k, tmp.centerY() + Ui.halfCap(menuOptionPaint), menuOptionPaint);
            if (menuChecked.contains(i)) {
                Symbols.draw(getContext(), c, "check", tmp.right - 44 * k, tmp.centerY(), 32 * k, menuOptionPaint.getColor());
            }
        }
        int more = Ui.alpha(tone(L_DIM, 0xFF98989D), a);
        float moreX = menuPanel.right - (MENU_PAD + 10) * k, moreY = menuPanel.top + (MENU_PAD + 22) * k;
        if (menuOptions.length > MENU_ROWS) {   // more above or below: the arrows beside the title
            c.save();
            c.rotate(180, moreX - 40 * k, moreY);
            Symbols.draw(getContext(), c, "chevron_down", moreX - 40 * k, moreY, 32 * k, menuFirst > 0 ? more : Ui.alpha(more, 0.3f * a));
            c.restore();
            Symbols.draw(getContext(), c, "chevron_down", moreX, moreY, 32 * k,
                    menuFirst + MENU_ROWS < menuOptions.length ? more : Ui.alpha(more, 0.3f * a));
        }
        c.restore();
    }

    /** OK on the Live TV tab: its categories, then their channels (LiveTvActivity, in its own process). */
    private void openLiveTv() {
        click.open();
        try {
            getContext().startActivity(new Intent(getContext(), LiveTvActivity.class));
        } catch (RuntimeException e) {
            AppLog.w("live tv: " + e);
        }
    }

    private void selectTab(int index) {
        if (index == tab || index >= TAB_KIND.length) return;   // Live TV keeps the cards of the tab before it
        tab = index;
        // A tab opens at its first pick, its row at the start: at once, as sliding back would first show the new
        // tab's cards scrolled to where the last tab was.
        cardIndex = 0;
        aim(cardOpen, 0, true);
        cardScroll.snap(0);
        updateCards();
        heroDirty = true;
    }

    /**
     * Background: the focused card's photo, heavily blurred and almost white; without it, a light gradient. At night,
     * the same photo almost black (or a dark gradient), drawn on top during the transition.
     */
    private void drawLightSky(Canvas c) {
        long up = SystemClock.uptimeMillis();
        float e = bgFadeAt == 0 ? 1 : fadeEase(bgFadeAt, up);
        boolean fading = bgFadeAt != 0;
        // Drawer open: the background lightens (by day) or darkens (at night), as a filter on the drawing itself.
        android.graphics.ColorFilter v = veil(tone(0.32f, 0.42f) * Ui.clamp(drawer.value), blend(0xFFFFFFFF, 0xFF000000, night));
        if (bgTo == null || (fading && bgFrom == null)) {
            // This fork: a sky by day (light blue to lilac, a soft light at the top left) and a deep blue at night
            // (navy to near black, a blue glow at the top right), instead of plain gray and black.
            if (lightGradient == null) lightGradient = Ui.gradient(h, DAY_TOP, DAY_BOTTOM);
            if (nightGradient == null) nightGradient = Ui.gradient(h, NIGHT_TOP, NIGHT_BOTTOM);
            if (dayGlow == null) {
                dayGlow = new android.graphics.RadialGradient(500 * k, 150 * k, 700 * k, 0x59FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
                nightGlow = new android.graphics.RadialGradient(1500 * k, 200 * k, 800 * k, 0x592A4C9C, 0x002A4C9C, Shader.TileMode.CLAMP);
            }
            fill.setColorFilter(v);
            fill.setColor(0xFF000000);
            if (continueMode()) {
                drawTint(c);
            } else if (night < 0.999f) {
                fill.setShader(lightGradient);
                c.drawRect(screen, fill);
                fill.setShader(dayGlow);
                c.drawRect(screen, fill);
            }
            if (night > 0.001f && !continueMode()) {
                fill.setAlpha(Math.round(255 * night));
                fill.setShader(nightGradient);
                c.drawRect(screen, fill);
                fill.setShader(nightGlow);
                c.drawRect(screen, fill);
                fill.setAlpha(255);
            }
            fill.setShader(null);
            fill.setColorFilter(null);
        }
        imagePaint.setColorFilter(v);
        if (fading && bgFrom != null) drawLightImage(c, bgFrom, bgTo == null ? 1 - e : 1);
        if (bgTo != null) drawLightImage(c, bgTo, fading ? e : 1);
        imagePaint.setColorFilter(null);
    }

    /** The card's colour as a pale tint by day, a deep one at night, with a fixed shade toward the bottom. */
    private void drawTint(Canvas c) {
        fill.setShader(null);
        fill.setColor(tintColor(blend(tintFrom, tintTo, Ui.clamp(tintMix.value))));
        c.drawRect(screen, fill);
        if (tintShade == null) tintShade = new LinearGradient(0, 0, 0, h, 0x00000000, 0x33000000, Shader.TileMode.CLAMP);
        fill.setShader(tintShade);
        c.drawRect(screen, fill);
        fill.setShader(null);
    }

    /** The colour to ease toward: the focused card's (or the last one focused), once its picture is in. */
    private void updateTint() {
        if (!continueMode() || watching.isEmpty()) {
            if (tinted) {
                tinted = false;
                tintFrom = tintTo = TINT_WAIT;
                tintMix.snap(1);
                sky.invalidate();
                platter.invalidate();
                if (bgTo == null && bgFadeAt == 0) neutralGlass();
            }
            return;
        }
        WatchNext.Item it = watching.get(Math.min(watchIndex, watching.size() - 1));
        Integer color = watchArt.color(it.pictureKey, it.bannerKey);
        if (color == null || tinted && color == tintTo) return;
        // The first colour eases in from TINT_WAIT like any other change: no jump when the pictures arrive.
        tinted = true;
        tintFrom = blend(tintFrom, tintTo, Ui.clamp(tintMix.value));
        tintTo = color;
        tintMix.snap(0);
        tintMix.target = 1;
        easeGlass();
        sky.invalidate();
        platter.invalidate();
        drawerDirty = heroDirty = true;
        wake();
    }

    /**
     * The glass eases from the old tint to the new one with the background: both as images, blended by the doFrame
     * (Android 13+, where the glass reads them). Before that, the glass is a flat fill of glassLight(), which already
     * follows the tint: no images to fill on every move.
     */
    private void easeGlass() {
        if (bgTo != null || bgFadeAt != 0 || Build.VERSION.SDK_INT < 33) return;
        if (tintGlassPx == null) tintGlassPx = new int[Backdrop.GW * Backdrop.GH];
        plainImage(neutralGlassPx, Backdrop.GW, Backdrop.GH, tintFrom);
        plainImage(tintGlassPx, Backdrop.GW, Backdrop.GH, tintTo);
        scene.setGlassImages(neutralGlassPx, tintGlassPx);
        scene.setGlassMix(0);
        plainImage(neutralFrostPx, Backdrop.FW, Backdrop.FH, tintTo);   // the drawer's glass: closed while the row moves
        scene.setFrost(neutralFrostPx);
        nightPair = false;
        glassEasing = true;
    }

    private void drawLightImage(Canvas c, Backdrop b, float alpha) {
        if (night < 0.999f || b.nightImage == null) drawImage(c, b.lightImage, alpha);
        if (night > 0.001f) drawImage(c, b.nightImage, alpha * night);
    }

    private void drawLightTop(Canvas c) {
        applyTone();
        if (clockMode()) {
            titleRight = 0;
            drawClock(c);
            drawGames(c);
            drawInfoRing(c);
            if (HomeData.coinCount() > 0 || playingTab != null) drawQuotes(c);
            return;
        }
        String hello = picksMode() ? Ui.tr("For You") : Ui.tr("Continue Watching");
        c.drawText(hello, MARGIN * k - Ui.leftBearing(lTitle, hello), L_TITLE_BASE * k, lTitle);
        titleRight = MARGIN * k + lTitle.measureText(hello);
        if (!picksMode()) {
            if (continueMode()) drawWatchRow(c);
            if (HomeData.coinCount() > 0 || playingTab != null) drawQuotes(c);
            return;
        }
        // Text tabs (the selected one in bold, in the main text color); with focus on the tabs, the selected one gets
        // the white pill with a shadow and grows a little (the tvOS focus).
        for (int i = 0; i < TABS; i++) {
            RectF r = topRects[i];
            // Live TV is never the selected tab: it gets the pill only while focused.
            boolean on = i == tab || i == LIVE_TAB;
            float focus = Ui.clamp(topFocus[i == LIVE_TAB ? LIVE_TAB : tab].value);
            if (on && focus > 0.01f) {
                float s = 1 + 0.05f * focus;
                cell.set(r.centerX() - r.width() * s / 2, r.centerY() - r.height() * s / 2,
                        r.centerX() + r.width() * s / 2, r.centerY() + r.height() * s / 2);
                float rr = cell.height() / 2;
                if (focus > 0.01f) {
                    tmp.set(cell);
                    tmp.offset(0, 8 * k * focus);
                    shadow.setColor(Ui.alpha(0xFF000000, tone(0.22f, 0.4f) * focus));
                    shadows.draw(c, tmp, rr, SHADOW_BLUR * k, shadow);
                }
                fill.setShader(null);
                fill.setColor(Ui.alpha(0xFFFFFFFF, focus));
                c.drawRoundRect(cell, rr, rr, fill);
            }
            Paint p = i == tab || i == LIVE_TAB && focus > 0.01f ? lTabOn : lTab;
            if (i == tab) lTabOn.setColor(blend(tone(L_INK, WHITE), L_INK, focus));   // always dark on the white pill
            else if (p == lTabOn) lTabOn.setColor(blend(tone(L_DIM, 0xFF8E8E93), L_INK, focus));
            c.drawText(tabs()[i], r.centerX() - p.measureText(tabs()[i]) / 2, r.centerY() + Ui.halfCap(p), p);
        }
        layoutCards();
        int top = -1;
        int slots = cardSlots;   // the others aren't drawn: at 3, no card peeks in at the right edge
        for (int i = 0; i < slots; i++) if (cardFocus[i].value > 0.02f && (top < 0 || cardFocus[i].value > cardFocus[top].value)) top = i;
        for (int i = 0; i < slots; i++) if (i != top) drawLightCard(c, i);
        if (top >= 0) drawLightCard(c, top);
        if (HomeData.coinCount() > 0 || playingTab != null) drawQuotes(c);
    }

    private boolean picksOn() {
        return Recs.hasKey(getContext());
    }

    // MARK: - Recent news (this fork)

    /** Every 15 minutes while the home screen shows the clock. */
    private final Runnable newsTick = new Runnable() {
        @Override public void run() {
            handler.removeCallbacks(this);
            if (!running) return;
            if (clockMode()) news.refresh(() -> post(() -> {
                ticker.setLines(news.lines());
                updateTicker();
            }));
            updateTicker();
            handler.postDelayed(this, 15 * 60_000);
        }
    };

    /**
     * The ticker shows with the clock, where nothing else is drawn (the quotes and what's playing use that place too),
     * in the text colors of the time of day.
     */
    private void updateTicker() {
        if (ticker == null) return;
        if (!ticker.hasItems() && !news.lines().isEmpty()) ticker.setLines(news.lines());
        tickerWanted = running && clockMode() && ticker.hasItems() && HomeData.coinCount() == 0 && playingTab == null;
        if (tickerWanted) ticker.setColors(tone(L_INK, WHITE), tone(L_DIM, 0xB3FFFFFF));
        motionDirty = true;   // updateMotion shows it, moving with the clock
        if (running) wake();   // the frame loop may be resting
    }

    // MARK: - Today's games (this fork)

    /** Every minute while a game is on (or about to start), else every 15; only while the clock shows. */
    private final Runnable gamesTick = new Runnable() {
        @Override public void run() {
            handler.removeCallbacks(this);
            if (!running) return;
            if (gView < 0) {
                gView = Prefs.gamesView();
                if (gView > 0) gLastTable = gView;
            }
            if (clockMode()) games.refresh(getContext(), () -> post(HomeView.this::gamesChanged));
            if (clockMode() && gView > 0) standings.refresh(getContext(), false, () -> post(HomeView.this::gamesChanged));
            handler.postDelayed(this, games.busyMinute() ? 60_000 : 15 * 60_000);
        }
    };

    private void gamesChanged() {
        if (gLoading && !(tableShown() ? standings.loading() : games.loading())) gLoading = false;
        fitGames();
        heroDirty = true;
        heroLayer.invalidate();
    }

    // The panel's measures (1920x1080 space): from just right of the clock to the content's edge, below the corner
    // buttons' names and above the shelf. Each game is one card: time and league, the teams, the stadium, the channels.
    // G_ROW holds the time and the teams; a line more for the stadium and one for the channels.
    private static final float G_LEFT = 690, G_TOP = 200, G_BOTTOM = 790, G_HEAD = 72, G_ROW = 72, G_VENUE = 24, G_LINE = 23,
            G_GAP = 8;

    /** The games to draw and their names cut to fit, made when they change (never while drawing). */
    private void fitGames() {
        if (gTeam == null) return;
        List<Games.Game> list = games.shown();
        float cx = gamesCenter(), wide = (CONTENT_R - G_LEFT - 68) * k,
                room = cx - 66 * k - (G_LEFT + 34) * k, roomAway = CONTENT_R * k - 34 * k - (cx + 128 * k);
        int size = list.size();
        String[] home = new String[size], away = new String[size], scores = new String[size], leagues = new String[size];
        String[] chans = new String[size], venues = new String[size];
        float row = G_ROW;
        for (int i = 0; i < size; i++) {
            Games.Game g = list.get(i);
            home[i] = fit(g.home, gTeam, room);
            away[i] = fit(g.away, gTeam, roomAway);
            leagues[i] = fit(g.league, gLeague, wide / 2);
            chans[i] = channelLine(g.channels, wide);
            venues[i] = fit(g.venue, gVenue, wide);
            boolean started = !"pre".equals(g.state) && !g.homeScore.isEmpty();
            scores[i] = g.race ? "" : started ? g.homeScore + " \u2013 " + g.awayScore : "\u00d7";   // F1: no "×" (this fork)
            row = Math.max(row, rowHeight(venues[i], chans[i]));
        }
        gHome = home;
        gAway = away;
        gScores = scores;
        gLeagues = leagues;
        gChannels = chans;
        gVenues = venues;
        gCount = size;
        gRowH = row;
        gVisible = (int) ((G_BOTTOM - G_TOP - G_HEAD - 4 + G_GAP) / (gRowH + G_GAP));
        gScroll = Math.max(0, Math.min(gScroll, size - gVisible));
        long at = tableShown() ? standings.loadedAt() : games.loadedAt();
        gUpdated = gLoading ? "\u2026" : at == 0 ? ""
                : new java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(new java.util.Date(at));
        gShown = list;
        tScroll = Math.max(0, Math.min(tScroll, tableRows().size() - T_VISIBLE));
        gHeading = tableShown() ? tableTitle() : games.today() ? Ui.tr("games|Today's games") : Ui.tr("games|Next games");
        if (listSize() == 0 && gFocus == G_LIST) gFocus = G_FILTER;   // nothing to scroll: the buttons
        if (zone == Z_GAMES && !gamesShown()) {   // the panel went away under the focus
            zone = Z_SHELF;
            retarget(false);
        }
    }

    private static float rowHeight(String venue, String channels) {
        return G_ROW + (venue.isEmpty() ? 0 : G_VENUE) + (channels.isEmpty() ? 0 : G_LINE);
    }

    /** Where it's on, in one line of whole channels; what doesn't fit ends it as "+1". "" when unknown. */
    private String channelLine(String channels, float room) {
        String line = channels;
        int more = 0;
        while (gChannel.measureText(more == 0 ? line : line + " +" + more) > room && line.contains(", ")) {
            line = line.substring(0, line.lastIndexOf(", "));
            more++;
        }
        return fit(more == 0 ? line : line + " +" + more, gChannel, room);
    }

    /** A name in its room: smaller is not an option here (one size per row), so the end goes. */
    private static String fit(String name, Paint p, float room) {
        if (p.measureText(name) <= room) return name;
        TextPaint tp = new TextPaint(p);
        return TextUtils.ellipsize(name, tp, room, TextUtils.TruncateAt.END).toString();
    }

    /** The x of the score column. */
    private float gamesCenter() {
        return (G_LEFT + CONTENT_R) / 2 * k;
    }

    /**
     * The panel at the right of the clock. At its top the filter's button, the title, the refresh button and the time of
     * the last answer; then each game on its own soft card: the time or state and the league, home, crests and score,
     * away, the stadium and the channels.
     */
    private void drawGames(Canvas c) {
        List<Games.Game> list = gShown;
        if (!gamesShown() || gTitle == null) return;
        boolean table = tableShown();
        List<Standings.Row> standing = tableRows();
        int total = table ? standing.size() : Math.min(gCount, list.size()), visible = table ? T_VISIBLE : gVisible;
        int from = Math.min(table ? tScroll : gScroll, Math.max(0, total - 1)), to = Math.min(total, from + visible);
        float left = G_LEFT * k, right = CONTENT_R * k, top = G_TOP * k, cx = gamesCenter();
        float rows = total == 0 ? G_ROW + G_GAP : table ? T_HEAD + (to - from) * (T_ROW + T_GAP) - T_GAP + G_GAP : (to - from) * (gRowH + G_GAP);
        gamesCard.set(left, top, right, top + (G_HEAD + rows - G_GAP + 12) * k);
        drawerCard(c, gamesCard);
        int ink = tone(L_INK, WHITE), dim = tone(L_DIM, 0xB3FFFFFF);
        gTitle.setColor(ink);
        gRow.setColor(tone(0x142C5AA0, 0x17FFFFFF));   // each game on its own soft card (this fork: a touch of blue)
        gLeague.setColor(ink);
        gChannel.setColor(dim);
        gVenue.setColor(ink);
        gTeam.setColor(ink);
        gScore.setColor(ink);
        c.drawText(gHeading, cx, top + 50 * k, gTitle);
        gTime.setColor(dim);
        c.drawText(gUpdated, right - 28 * k, top + 47 * k, gTime);
        float timeW = Math.max(gTime.measureText("00:00"), gTime.measureText(gUpdated));
        gRefreshRect.set(right - 28 * k - timeW - 56 * k, top + 17 * k, right - 28 * k - timeW - 12 * k, top + 61 * k);
        c.drawRoundRect(gRefreshRect, 22 * k, 22 * k, gRow);
        Symbols.draw(getContext(), c, "refresh", gRefreshRect.centerX(), gRefreshRect.centerY(), 28 * k, ink);
        float logo = 36 * k;
        if (table && total > 0) drawTable(c, standing, from, to, ink, dim);
        for (int i = from; !table && i < to; i++) {
            Games.Game g = list.get(i);
            float y = top + (G_HEAD + (i - from) * (gRowH + G_GAP)) * k;
            cell.set(left + 16 * k, y, right - 16 * k, y + gRowH * k);
            c.drawRoundRect(cell, 18 * k, 18 * k, gRow);
            y += (gRowH - rowHeight(gVenues[i], gChannels[i])) / 2 * k;   // a game without channels: its lines in the middle
            if (g.live()) {
                gStatus.setColor(0xFFE0382E);
                c.drawCircle(left + 40 * k, y + 18 * k, 6 * k, gDot);
                c.drawText(g.status, left + 54 * k, y + 26 * k, gStatus);
            } else {
                gStatus.setColor(dim);
                c.drawText(g.status, left + 34 * k, y + 26 * k, gStatus);
            }
            c.drawText(gLeagues[i], cx, y + 26 * k, gLeague);
            float mid = y + 52 * k, base = mid + 9 * k;
            c.drawText(gHome[i], cx - 66 * k - gTeam.measureText(gHome[i]), base, gTeam);
            if (g.homeLogo != null) {
                gLogoRect.set(cx - 56 * k, mid - logo / 2, cx - 56 * k + logo, mid + logo / 2);
                c.drawBitmap(g.homeLogo, null, gLogoRect, gLogo);
            }
            c.drawText(gScores[i], cx + 30 * k, base + 1 * k, gScore);
            if (g.awayLogo != null) {
                gLogoRect.set(cx + 80 * k, mid - logo / 2, cx + 80 * k + logo, mid + logo / 2);
                c.drawBitmap(g.awayLogo, null, gLogoRect, gLogo);
            }
            c.drawText(gAway[i], cx + 128 * k, base, gTeam);
            float line = y + 67 * k;
            if (!gVenues[i].isEmpty()) {
                line += G_VENUE * k;
                c.drawText(gVenues[i], cx, line - 2 * k, gVenue);
            }
            if (!gChannels[i].isEmpty()) c.drawText(gChannels[i], cx, line + (G_LINE - 1) * k, gChannel);
        }
        if (total == 0) {
            gTime.setTextAlign(Paint.Align.CENTER);
            c.drawText(table ? Ui.tr(standings.loading() ? "games|Looking for the table…" : "games|The table isn't available now.")
                    : gLoading || games.loadedAt() == 0 ? Ui.tr("games|Looking for games…")
                    : Ui.tr("games|No games found for this filter."), cx, top + (G_HEAD + 44) * k, gTime);
            gTime.setTextAlign(Paint.Align.RIGHT);
        }
        if (night < 0.999f && bgTo == null) {   // over your photo the panel keeps the photo's colors
            // This fork: by day the whole panel (its glass and the games' cards) takes the sky behind it, as in the
            // preview: each colour moves from the old gray background's to the sky's at that height (times, then plus),
            // so the white and grays turn blue to lilac while the text stays dark.
            if (gTint == null) {
                gTint = new Paint(Paint.ANTI_ALIAS_FLAG);
                gTint.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.MULTIPLY));
                gAdd = new Paint(Paint.ANTI_ALIAS_FLAG);
                gAdd.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD));
                gGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
                gGlow.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD));
            }
            float day = 1 - night, pTop = gamesCard.top, pBottom = gamesCard.bottom;
            if (pTop != gTintTop || pBottom != gTintBottom || day != gTintDay) {   // made again only when these change
                gTintTop = pTop;
                gTintBottom = pBottom;
                gTintDay = day;
                int[] t = skyShift(pTop / h, day), b = skyShift(pBottom / h, day);
                gTint.setShader(new LinearGradient(0, pTop, 0, pBottom, t[0], b[0], Shader.TileMode.CLAMP));
                // The glass already shows some of the sky behind it, which leaves the panel bluer than the preview:
                // a little red back, more towards the bottom (measured on the TV against the preview).
                gAdd.setShader(new LinearGradient(0, pTop, 0, pBottom, warm(t[1], pTop / h, day), warm(b[1], pBottom / h, day),
                        Shader.TileMode.CLAMP));
                // And the preview's soft light from the top left reaches the panel's left side.
                int[] glow = new int[5];
                float[] at = {0, 0.25f, 0.5f, 0.75f, 1};
                for (int i = 0; i < 5; i++) {
                    float g = (float) Math.exp(-4 * at[i] * at[i]) * day;
                    glow[i] = 0xFF000000 | Math.round(10 * g) << 16 | Math.round(8 * g) << 8;
                }
                glow[4] = 0xFF000000;
                android.graphics.RadialGradient rg = new android.graphics.RadialGradient(0, 0, 1400 * k, glow, at, Shader.TileMode.CLAMP);
                android.graphics.Matrix mx = new android.graphics.Matrix();
                mx.setScale(1, 0.6f);
                mx.postTranslate(500 * k, 150 * k);
                rg.setLocalMatrix(mx);
                gGlow.setShader(rg);
            }
            c.drawRoundRect(gamesCard, 30 * k, 30 * k, gTint);
            c.drawRoundRect(gamesCard, 30 * k, 30 * k, gAdd);
            c.drawRoundRect(gamesCard, 30 * k, 30 * k, gGlow);
        }
        // The filter's button over the sky's colors: with a filter on, its red stays red. What opens a table is blue.
        // Over a table it turns to the next one, and the button beside it goes back to the events.
        boolean red = !table && games.filtered();
        String word = !table ? Ui.tr("games|Filter") : gView - 1 == Standings.LEAGUE ? Ui.tr("games|Drivers")
                : gView - 1 == Standings.DRIVERS ? Ui.tr("games|Constructors") : Games.leagueNames().get(0);
        gFilterRect.set(left + 20 * k, top + 17 * k, left + 60 * k + gButton.measureText(word), top + 61 * k);
        gStatus.setColor(table ? G_BLUE : 0xFFE0382E);
        c.drawRoundRect(gFilterRect, 16 * k, 16 * k, table || red ? gStatus : gRow);
        gButton.setColor(table || red ? WHITE : ink);
        c.drawText(word, gFilterRect.centerX(), gFilterRect.centerY() + Ui.halfCap(gButton), gButton);
        String turn = Ui.tr(table ? "games|Back" : "games|Table");
        gTableRect.set(gFilterRect.right + 12 * k, gFilterRect.top, gFilterRect.right + 52 * k + gButton.measureText(turn), gFilterRect.bottom);
        gStatus.setColor(G_BLUE);
        c.drawRoundRect(gTableRect, 16 * k, 16 * k, table ? gRow : gStatus);
        gButton.setColor(table ? ink : WHITE);
        c.drawText(turn, gTableRect.centerX(), gTableRect.centerY() + Ui.halfCap(gButton), gButton);
        boolean focused = zone == Z_GAMES && !sheetOpen && !drawerOpen;
        if (focused && gFocus != G_LIST) {
            gRing.setColor(ink);
            tmp.set(gFocus == G_FILTER ? gFilterRect : gFocus == G_TABLE ? gTableRect : gRefreshRect);
            tmp.inset(-4 * k, -4 * k);
            float r = (gFocus == G_REFRESH ? 26 : 20) * k;
            c.drawRoundRect(tmp, r, r, gRing);
        } else if (focused) {
            gRing.setColor(tone(L_INK, WHITE));
            float r = 30 * k + 2 * k;
            tmp.set(gamesCard);
            tmp.inset(-2 * k, -2 * k);
            c.drawRoundRect(tmp, r, r, gRing);
        }
        if (total > visible) drawGamesArrows(c, total, from, visible, ink);
    }

    /** A table's rows: the place, the crest (a flag, a constructor's color), the name and the numbers. */
    private void drawTable(Canvas c, List<Standings.Row> rows, int from, int to, int ink, int dim) {
        boolean league = gView - 1 == Standings.LEAGUE;
        float left = G_LEFT * k, right = CONTENT_R * k, top = (G_TOP + G_HEAD) * k;
        String[] heads = league ? new String[] {Ui.tr("games|P"), Ui.tr("games|GP"), Ui.tr("games|W"), Ui.tr("games|D"), Ui.tr("games|L"), Ui.tr("games|GD")}
                : new String[] {Ui.tr("games|Points"), Ui.tr("games|Behind")};
        float pitch = (league ? 88 : 180) * k, first = right - (league ? 70 : 110) * k - pitch * (heads.length - 1);
        tHead.setColor(dim);
        for (int i = 0; i < heads.length; i++) c.drawText(heads[i], first + i * pitch, top + 18 * k, tHead);
        Set<String> mine = league ? games.teamIds() : java.util.Collections.<String>emptySet();   // the filter's teams stand out
        for (int i = from; i < to; i++) {
            Standings.Row r = rows.get(i);
            float y = top + (T_HEAD + (i - from) * (T_ROW + T_GAP)) * k, mid = y + T_ROW / 2 * k;
            cell.set(left + 16 * k, y, right - 16 * k, y + T_ROW * k);
            c.drawRoundRect(cell, 14 * k, 14 * k, gRow);
            if (mine.contains(r.id)) {
                c.drawRoundRect(cell, 14 * k, 14 * k, gRow);
                gTrack.setColor(ink);
                c.drawLine(cell.left + 7 * k, y + 12 * k, cell.left + 7 * k, y + (T_ROW - 12) * k, gTrack);
            }
            // The Brasileirão's last four go down: their place in red.
            tValue.setColor(league && rows.size() == 20 && i >= 16 ? 0xFFE0382E : dim);
            c.drawText(String.valueOf(r.rank > 0 ? r.rank : i + 1), left + 56 * k, mid + Ui.halfCap(tValue), tValue);
            Bitmap logo = r.logo;
            if (logo != null) {
                gLogoRect.set(left + 88 * k, mid - 16 * k, left + 120 * k, mid + 16 * k);
                c.drawBitmap(logo, null, gLogoRect, gLogo);
            } else if (r.color != 0) {
                gDot.setColor(r.color);
                c.drawCircle(left + 104 * k, mid, 10 * k, gDot);
                gDot.setColor(0xFFE0382E);
            }
            tName.setColor(ink);
            c.drawText(r.name, left + 138 * k, mid + Ui.halfCap(tName), tName);
            for (int v = 0; v < r.values.length && v < heads.length; v++) {
                Paint p = v == 0 ? gScore : tValue;   // the points weigh more
                p.setColor(v == 0 ? ink : dim);
                c.drawText(r.values[v], first + v * pitch, mid + Ui.halfCap(p), p);
            }
        }
    }

    private boolean tableShown() {
        return gView > 0;
    }

    private List<Standings.Row> tableRows() {
        return tableShown() ? standings.table(gView - 1).rows : java.util.Collections.<Standings.Row>emptyList();
    }

    /** What the panel's list holds now: the table's rows or the events. */
    private int listSize() {
        return tableShown() ? tableRows().size() : gCount;
    }

    private String tableTitle() {
        int which = gView - 1;
        String name = which == Standings.LEAGUE ? Games.leagueNames().get(0)
                : Ui.tr(which == Standings.DRIVERS ? "games|Formula 1 drivers" : "games|Formula 1 constructors");
        return (name + " " + standings.table(which).season).trim();
    }

    /** Turns the panel to the events (0) or to a table, and remembers it. */
    private void showGamesView(int view) {
        gView = view;
        if (view > 0) gLastTable = view;
        tScroll = 0;
        gLoading = false;
        Prefs.setGamesView(view);
        if (view > 0) standings.refresh(getContext(), false, () -> post(HomeView.this::gamesChanged));
        gamesChanged();
    }

    /**
     * Outside the panel, at the right: an up and a down arrow, lit while there are more games that way, and between
     * them a track whose thumb shows where the list is.
     */
    private void drawGamesArrows(Canvas c, int total, int from, int visible, int ink) {
        float x = (CONTENT_R + 40) * k, upY = gamesCard.top + 30 * k, downY = gamesCard.bottom - 30 * k, size = 34 * k;
        boolean up = from > 0, down = from + visible < total;
        int faint = Ui.alpha(ink, 0.22f);
        c.save();
        c.rotate(180, x, upY);
        Symbols.draw(getContext(), c, "chevron_down", x, upY, size, up ? ink : faint);
        c.restore();
        Symbols.draw(getContext(), c, "chevron_down", x, downY, size, down ? ink : faint);
        float t0 = upY + 34 * k, t1 = downY - 34 * k;
        if (t1 <= t0) return;
        gTrack.setColor(faint);
        c.drawLine(x, t0, x, t1, gTrack);
        float span = t1 - t0, thumb = Math.max(24 * k, span * visible / total);
        float at = t0 + (span - thumb) * from / Math.max(1, total - visible);
        gTrack.setColor(ink);
        c.drawLine(x, at, x, at + thumb, gTrack);
    }

    /** The box on the left, while it holds the focus: a ring around the city, the clock, the weather and the news. */
    private void drawInfoRing(Canvas c) {
        if (zone != Z_INFO || sheetOpen || drawerOpen || gRing == null) return;
        // As tall as the games panel beside it: the same top, the same bottom; never shorter than the clock and the
        // weather (this fork: a panel of one game left them out).
        float bottom = Math.max((weatherTwoLines ? 698 : 652) * k, gamesShown() && gamesCard.bottom > 0 ? gamesCard.bottom : 0);
        infoCard.set((MARGIN - 28) * k, G_TOP * k, (G_LEFT - 22) * k, bottom);
        gRing.setColor(tone(L_INK, WHITE));
        c.drawRoundRect(infoCard, 30 * k, 30 * k, gRing);
    }

    /**
     * This fork: at height y (0 to 1), what turns the old gray background into the sky: a colour to multiply by and one
     * to add (each channel), eased toward no change as the day fades out.
     */
    /** This fork: the red that the games panel lacks by day at height y (0..1), added to an ADD color. */
    private static int warm(int add, float y, float day) {
        int r = Math.min(255, ((add >> 16) & 255) + Math.round(Math.max(0, -2.4f + 16.8f * y) * day));
        return (add & 0xFF00FFFF) | r << 16;
    }

    private static int[] skyShift(float y, float day) {
        int sky = blend(DAY_TOP, DAY_BOTTOM, y), gray = blend(0xFFF5F5F7, 0xFFE2E2E7, y);
        int mul = 0xFF000000, add = 0xFF000000;
        for (int sh = 0; sh <= 16; sh += 8) {
            float n = (sky >> sh) & 255, o = (gray >> sh) & 255;
            float m = Math.min(1, n / o), a = Math.max(0, n - o * m);
            mul |= Math.round(255 * (1 - (1 - m) * day)) << sh;
            add |= Math.round(a * day) << sh;
        }
        return new int[] {mul, add};
    }

    /** ▲ ▼ on the panel: one game up or down; past either end, the focus leaves it. True if it scrolled. */
    private boolean scrollGames(int dy) {
        boolean table = tableShown();
        int next = (table ? tScroll : gScroll) + dy;
        if (next < 0 || next + (table ? T_VISIBLE : gVisible) > listSize()) return false;
        if (table) tScroll = next;
        else gScroll = next;
        heroDirty = true;
        heroLayer.invalidate();
        click.move();
        return true;
    }

    /** The panel shows: the clock is at the top and there are games, or a filter that leaves none (to change it). */
    private boolean gamesShown() {
        return clockMode() && (gCount > 0 || games.filtered() || tableShown());
    }

    private void gamesFocus() {
        heroDirty = true;
        heroLayer.invalidate();
    }

    /** OK on one of the panel's buttons. */
    private void pressGames() {
        if (gFocus == G_FILTER && !tableShown()) {
            showGamesFilter(0);
            return;
        }
        click.open();
        if (gFocus != G_REFRESH) {
            showGamesView(gFocus == G_FILTER ? gView % Standings.TABLES + 1 : tableShown() ? 0 : gLastTable);
            return;
        }
        gLoading = true;
        if (tableShown()) {
            standings.refresh(getContext(), true, () -> post(HomeView.this::gamesChanged));
            gamesChanged();
            return;
        }
        games.refresh(getContext(), () -> post(HomeView.this::gamesChanged));
        gamesChanged();
    }

    /** The arrows inside the panel: its two buttons, then the list. True if the focus stayed in it. */
    private boolean moveGames(int dx, int dy) {
        if (gFocus == G_LIST) {
            if (dx != 0) {   // from any row: left to the filter, right to the refresh button
                gFocus = dx < 0 ? G_FILTER : G_REFRESH;
            } else {
                if (scrollGames(dy)) return true;
                if (dy > 0) return false;
                gFocus = G_FILTER;
            }
        } else if (dx != 0) {
            int next = gFocus + dx;
            if (next > G_REFRESH) return true;
            if (next < G_FILTER) return false;
            gFocus = next;
        } else {
            if (dy < 0 || listSize() == 0) return false;
            gFocus = G_LIST;
        }
        gamesFocus();
        click.move();
        return true;
    }

    private void drawClock(Canvas c) {
        float x = MARGIN * k;
        if (!greeting.isEmpty()) {   // centered at the top, at the corner buttons' height
            lGreeting.setColor(tone(L_INK, WHITE));
            c.drawText(greeting, w / 2f, (L_BUTTON_CY + 20) * k, lGreeting);
        }
        if (!birthday.isEmpty()) {   // between the greeting and the panel
            lBirthday.setColor(tone(L_INK, WHITE));
            c.drawText("\uD83C\uDF82  " + birthday, w / 2f, 172 * k, lBirthday);
        }
        if (!cityLine.isEmpty()) {
            lCity.setColor(tone(L_INK, WHITE));
            c.drawText(cityLine, x - Ui.leftBearing(lCity, cityLine), (L_DATE_BASE - 50) * k, lCity);
        }
        // The longest dates ("Segunda-feira, 30 de novembro de 2026") shrink a little to end before the games panel.
        lDate.setTextSize(34 * k);
        float dateRoom = (G_LEFT - 24) * k - x, dateWidth = lDate.measureText(dateText);
        if (dateWidth > dateRoom) lDate.setTextSize(34 * k * dateRoom / dateWidth);
        c.drawText(dateText, x - Ui.leftBearing(lDate, dateText), L_DATE_BASE * k, lDate);
        c.drawText(clockText, x - Ui.leftBearing(lClock, clockText), L_CLOCK_BASE * k, lClock);
        HomeData.Weather wx = data.weather;
        if (!Prefs.weather() || Double.isNaN(wx.temp)) return;
        if (data.weatherAt != weatherLineAt || Prefs.version != weatherLinePrefs || !Ui.language.equals(weatherLineLanguage)) {
            weatherLineAt = data.weatherAt;
            weatherLinePrefs = Prefs.version;
            weatherLineLanguage = Ui.language;
            weatherLine = HomeData.degrees(wx.temp) + "  " + HomeData.condition(wx.code, wx.isDay);
            weatherHighLow = HomeData.highLow(wx, "  ");
        }
        float size = 40 * k, base = L_WEATHER_BASE * k;
        String symbol = Symbols.weather(wx.code, wx.isDay);
        float sw = Symbols.width(getContext(), symbol, size);
        Symbols.draw(getContext(), c, symbol, x + sw / 2, base - Ui.halfCap(lWeather), size, lWeather.getColor());
        float tx = x + sw + 16 * k, room = (G_LEFT - 24) * k - tx;
        String whole = weatherHighLow.isEmpty() ? weatherLine : weatherLine + "   " + weatherHighLow;
        weatherTwoLines = !weatherHighLow.isEmpty() && lWeather.measureText(whole) > room;
        String first = weatherTwoLines ? weatherLine : whole;
        float wide = lWeather.measureText(first), was = lWeather.getTextSize();
        if (wide > room) lWeather.setTextSize(was * room / wide);   // a long condition shrinks a little, as the date
        c.drawText(first, tx, base, lWeather);
        lWeather.setTextSize(was);
        if (weatherTwoLines) c.drawText(weatherHighLow, tx, base + 46 * k, lWeather);
    }

    /**
     * Recommendation card: the title's photo (already at the focused card size, so it stays sharp), rounded corners and
     * a soft shadow; when focused, it grows 5%, rises and lights up its border. Below it, the title (and on the large
     * card, genre · runtime · service).
     */
    private void drawLightCard(Canvas c, int i) {
        RectF base = cardRects[i];
        if (base.right < 0 || base.left > getWidth()) return;   // slid off screen
        Recs.Pick p = i < cards.size() ? cards.get(i) : null;
        float v = cardFocus[i].value, f = Ui.clamp(v), s = 1 + 0.05f * v;
        float bw = base.width(), bh = base.height(), r0 = 18 * k;
        float cx = base.centerX(), cy = base.centerY() - 6 * k * v;
        cell.set(cx - bw * s / 2, cy - bh * s / 2, cx + bw * s / 2, cy + bh * s / 2);
        float r = r0 * s;
        c.save();
        c.translate(cx, cy);
        c.scale(s, s);
        tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
        tmp.offset(0, (10 + 14 * f) * k);
        shadowDeep.setColor(Ui.alpha(0xFF000000, tone(0.14f, 0.32f) + tone(0.2f, 0.28f) * f));
        shadows.draw(c, tmp, r0, DEEP_BLUR * k, shadowDeep);
        c.restore();
        Backdrop b = p == null ? null : recs.backdrop(p);
        Bitmap img = b == null ? null : b.wide;
        Recs.Poster poster = recs.poster(p);
        float open = Ui.clamp(cardOpen[i].value);
        if (poster != null) {   // narrow: the poster; as the card widens the backdrop fades in over it
            float back = img == null ? 0 : Ui.clamp((open - 0.1f) / 0.6f);
            if (back < 0.999f) coverImage(c, poster.bitmap, poster.shader, cell, r, 1);   // not once the backdrop covers it
            if (back > 0.001f) coverImage(c, img, b.wideShader, cell, r, back);
        } else if (img != null) {
            coverImage(c, img, b.wideShader, cell, r, 1);
        } else {
            fill.setShader(null);
            fill.setColor(tone(0xFFDADADF, 0xFF2C2C2E));
            c.drawRoundRect(cell, r, r, fill);
        }
        if (f > 0.01f) {
            if (lightSheens.length != cardRects.length) {
                lightSheens = new LinearGradient[cardRects.length];
                lightRims = new LinearGradient[cardRects.length];
            }
            if (lightSheens[i] == null) {   // in a unit box: the matrix below stretches them to the card as it widens
                lightSheens[i] = new LinearGradient(-0.5f, -0.5f, 0, 0.5f, 0x38FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
                lightRims[i] = new LinearGradient(0, -0.5f, 0, 0.5f, 0xE6FFFFFF, 0x59FFFFFF, Shader.TileMode.CLAMP);
            }
            imageMatrix.setScale(bw, bh);
            lightSheens[i].setLocalMatrix(imageMatrix);
            lightRims[i].setLocalMatrix(imageMatrix);
            int alpha = Math.round(255 * f);
            c.save();
            c.translate(cx, cy);
            c.scale(s, s);
            tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
            sheen.setShader(lightSheens[i]);
            sheen.setAlpha(alpha);
            c.drawRoundRect(tmp, r0, r0, sheen);
            sheen.setAlpha(255);
            rim.setShader(lightRims[i]);
            rim.setAlpha(alpha);
            rim.setStrokeWidth(2.5f * k / s);
            c.drawRoundRect(tmp, r0, r0, rim);
            rim.setStrokeWidth(2.5f * k);
            rim.setAlpha(255);
            c.restore();
        }
        // The cards peeking in at the sides show only their image: their text would start off screen.
        if (p == null || base.left < 0 || base.left > (CONTENT_R - 100) * k) return;
        fitPaint.set(lCardTitle);
        c.drawText(TextUtils.ellipsize(p.title, fitPaint, bw, TextUtils.TruncateAt.END).toString(), base.left, base.bottom + 46 * k, lCardTitle);
        if (open > 0.02f && p.meta != null && !p.meta.isEmpty()) {
            fitPaint.set(lCardMeta);
            int a = lCardMeta.getAlpha();
            lCardMeta.setAlpha(Math.round(a * open));
            c.drawText(TextUtils.ellipsize(p.meta, fitPaint, bw, TextUtils.TruncateAt.END).toString(), base.left, base.bottom + 80 * k, lCardMeta);
            lCardMeta.setAlpha(a);
        }
        // A narrow card shows only its title: why it's there (Trakt's "Up next: S2 E5") goes under it, fading into the
        // whole meta (which starts with it) as the card widens.
        if (open < 0.98f && p.tag != null) {
            fitPaint.set(lCardMeta);
            int a = lCardMeta.getAlpha();
            lCardMeta.setAlpha(Math.round(a * (1 - open)));
            c.drawText(TextUtils.ellipsize(p.tag, fitPaint, bw, TextUtils.TruncateAt.END).toString(), base.left, base.bottom + 80 * k, lCardMeta);
            lCardMeta.setAlpha(a);
        }
    }

    /**
     * The round buttons (Live TV, HDMI Inputs and Settings by default): icon-only glass circles (light by day, smoked at
     * night); the focused one turns white with a dark icon (the tvOS focus) and its name appears below it.
     */
    private void drawLightButtons(Canvas c) {
        applyTone();
        drawStatusIcons(c);
        for (int slot = 0; slot < lightButtons.size(); slot++) {
            int i = slot;
            // The lifted button passes over its neighbors while they exchange places.
            if (reorderTop && liftIndex >= 0 && liftIndex < lightButtons.size()) {
                if (slot == lightButtons.size() - 1) i = liftIndex;
                else if (slot >= liftIndex) i = slot + 1;
            }
            HomeApps.Item it = lightButtons.get(i);
            RectF r = topRects[TABS + i];
            float lift = reorderTop && i == liftIndex ? Math.max(0, moveLift.value) : 0;
            float dx = topSlide[i].value;
            boolean transform = dx != 0 || lift > 0.001f;
            if (transform) {
                c.save();
                c.translate(dx, -6 * k * lift);
                if (lift > 0.001f) c.rotate(wiggle * lift, r.centerX(), r.centerY());
            }
            float f = Ui.clamp(topFocus[TABS + i].value), s = 1 + 0.1f * f + LIFT_GROW * lift, rad = r.width() / 2 * s;
            cell.set(r.centerX() - rad, r.centerY() - rad, r.centerX() + rad, r.centerY() + rad);
            tmp.set(cell);
            tmp.offset(0, (6 + 8 * f) * k);
            shadow.setColor(Ui.alpha(0xFF000000, tone(0.1f, 0.3f) + tone(0.14f, 0.2f) * f));
            shadows.draw(c, tmp, rad, SHADOW_BLUR * k, shadow);
            scene.liquid(c, cell, rad, tone(glassLight(), SMOKE), tone(0.55f, 0.5f), tone(0.02f, 0.01f), 12 * k, 8 * k,
                    tone(0.6f, 0.45f), 1 - f);
            if (f > 0.01f) {
                fill.setShader(null);
                fill.setColor(Ui.alpha(0xFFFFFFFF, f));
                c.drawCircle(cell.centerX(), cell.centerY(), rad, fill);
            }
            Symbols.draw(getContext(), c, it.symbol, cell.centerX(), cell.centerY(), 27 * k * s,
                    blend(tone(L_INK, 0xEBFFFFFF), L_INK, f));
            if (f > 0.01f) {
                String label = it.label;
                float half = lTip.measureText(label) / 2;
                float x = Math.min(r.centerX(), CONTENT_R * k - half);
                lTip.setAlpha(Math.round(255 * f));
                c.drawText(label, x, r.bottom + (40 + 4 * f) * k, lTip);
            }
            if (transform) c.restore();
        }
        if (sleepText.isEmpty()) return;
        float right = (lightButtons.isEmpty() ? CONTENT_R * k : topRects[TABS].left) - 28 * k, cy = L_BUTTON_CY * k;
        float tw = lQuote.measureText(sleepText), size = lQuote.getTextSize();
        c.drawText(sleepText, right - tw, cy + Ui.halfCap(lQuote), lQuote);
        Symbols.draw(getContext(), c, "bedtime", right - tw - size * 0.9f, cy, size, lQuote.getColor());
    }

    /** Wi-Fi/Ethernet, Bluetooth (when something is connected) and a USB drive, at the top left. */
    private void drawStatusIcons(Canvas c) {
        if (!Prefs.statusIcons()) return;
        float height = L_STATUS * k, gap = L_STATUS_GAP * k;
        int color = Ui.alpha(tone(L_INK, 0xEBFFFFFF), 0.85f);
        float x = MARGIN * k;
        // The top title ("For You", or "Continue Watching") is on this line too: the icons start after it, not on it.
        if (!clockMode()) x += lTitle.measureText(picksMode() ? Ui.tr("For You") : Ui.tr("Continue Watching")) + gap;
        if (network != 0) x = drawStatusIcon(c, network == 2 ? "ethernet" : "wifi", x, height, gap, color);
        if (bluetoothConnected) x = drawStatusIcon(c, "bluetooth", x, height, gap, color);
        if (usbConnected) drawStatusIcon(c, "usb", x, height, gap, color);
    }

    /** Narrow symbols need a little more height to look as big as wide ones. */
    private static float statusScale(String name) {
        if ("bluetooth".equals(name)) return 1.18f;
        if ("usb".equals(name)) return 1.3f;
        return 1;
    }

    /** Draws a status icon left-aligned at `left`; returns where the next one starts. */
    private float drawStatusIcon(Canvas c, String name, float left, float height, float gap, int color) {
        float size = Symbols.pointSizeForHeight(getContext(), name, height * statusScale(name));
        float width = Symbols.width(getContext(), name, size);
        Symbols.draw(getContext(), c, name, left + width / 2, L_BUTTON_CY * k, size, color);
        return left + width + gap;
    }

    private boolean moveLight(int dx, int dy) {
        switch (zone) {
            case Z_SHELF:
                // Up from an empty shelf too: move()'s older zones (the hero, the corner capsule) aren't drawn any more.
                if (dy >= 0) return false;
                if (!picksMode()) {
                    // No tabs or picks: up goes to what you were watching, to the games, or to the corner buttons.
                    if (continueMode() && !watching.isEmpty()) {
                        zone = Z_WATCH;
                    } else if (clockMode()) {
                        zone = Z_INFO;
                        heroDirty = true;
                        heroLayer.invalidate();
                    } else if (!lightButtons.isEmpty()) {
                        zone = Z_TOP;
                        topIndex = TABS;
                    } else {
                        return true;
                    }
                    break;
                }
                if (cards.isEmpty()) {
                    if (!picksOn() && lightButtons.isEmpty()) return true;   // no tabs and no buttons above
                    zone = Z_TOP;
                    topIndex = picksMode() ? tab : TABS;
                } else {
                    zone = Z_CARDS;
                    cardIndex = nearest(cardRects, cards.size(), shelf.isEmpty() ? w / 2f : tileRects[shelfIndex].centerX());
                }
                break;
            case Z_CARDS:
                if (dx != 0) {
                    int next = Math.max(0, Math.min(cards.size() - 1, cardIndex + dx));
                    if (next == cardIndex) return true;
                    cardIndex = next;
                } else if (dy < 0) {
                    zone = Z_TOP;
                    topIndex = tab;     // as on Apple TV: moving up to the tabs focuses the selected tab
                } else {
                    zone = Z_SHELF;
                    if (!shelf.isEmpty()) shelfIndex = nearest(tileRects, tileRects.length, cardRects[cardIndex].centerX());
                }
                break;
            case Z_WATCH:
                if (dx != 0) {
                    int next = Math.max(0, Math.min(watching.size() - 1, watchIndex + dx));
                    if (next == watchIndex) return true;
                    watchIndex = next;
                } else if (dy < 0) {
                    if (lightButtons.isEmpty()) return true;
                    zone = Z_TOP;
                    topIndex = TABS;
                } else {
                    zone = Z_SHELF;
                }
                break;
            case Z_INFO:
                heroDirty = true;   // its ring (or the games') changes
                heroLayer.invalidate();
                if (dx > 0) {
                    if (!gamesShown()) return true;
                    zone = Z_GAMES;
                    gFocus = listSize() > 0 ? G_LIST : G_FILTER;
                } else if (dx < 0) {
                    return true;
                } else if (dy < 0) {
                    if (lightButtons.isEmpty()) return true;
                    zone = Z_TOP;
                    topIndex = TABS;
                } else {
                    zone = Z_SHELF;
                }
                break;
            case Z_GAMES:
                if (moveGames(dx, dy)) return true;
                if (dx < 0) {   // back to the box on the left
                    zone = Z_INFO;
                    heroDirty = true;
                    heroLayer.invalidate();
                    break;
                }
                heroDirty = true;   // the ring goes
                heroLayer.invalidate();
                if (dy > 0) {
                    zone = Z_SHELF;
                } else if (!lightButtons.isEmpty()) {
                    zone = Z_TOP;
                    topIndex = TABS;
                } else {
                    return true;
                }
                break;
            case Z_TOP:
                if (dx != 0 && !picksMode() && topIndex + dx < TABS) return true;   // no tabs to the left
                if (dy > 0 && !picksMode()) {
                    zone = continueMode() && !watching.isEmpty() ? Z_WATCH : clockMode() ? Z_INFO : Z_SHELF;
                    if (zone == Z_INFO) {
                        heroDirty = true;
                        heroLayer.invalidate();
                    }
                    break;
                }
                if (dx != 0) {
                    int next = Math.max(picksMode() ? 0 : TABS, Math.min(TABS - 1 + lightButtons.size(), topIndex + dx));
                    if (next == topIndex) return true;
                    topIndex = next;
                    if (topIndex < TABS) selectTab(topIndex);   // like Apple TV tabs: focusing a tab selects it
                } else if (dy > 0) {
                    if (cards.isEmpty()) {
                        zone = Z_SHELF;
                    } else {
                        zone = Z_CARDS;
                        cardIndex = nearest(cardRects, cards.size(), topRects[topIndex].centerX());
                    }
                } else if (topIndex < TABS && !lightButtons.isEmpty()) {
                    topIndex = TABS;   // up from the tabs reaches the corner buttons without walking the row
                } else {
                    return true;
                }
                break;
            default:
                return false;
        }
        retarget(false);
        click.move();
        return true;
    }

    private static int nearest(RectF[] rects, int count, float x) {
        int best = 0;
        float bestDistance = Float.MAX_VALUE;
        for (int i = 0; i < Math.min(count, rects.length); i++) {
            float d = Math.abs(rects[i].centerX() - x);
            if (d < bestDistance) {
                bestDistance = d;
                best = i;
            }
        }
        return best;
    }

    // MARK: - Helpers

    /** Rounds a shape's edges to whole pixels (crisp at rest; a scale animation moves them again). */
    private static void snap(RectF r) {
        r.set(Math.round(r.left), Math.round(r.top), Math.round(r.right), Math.round(r.bottom));
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = Ui.clamp((x - e0) / (e1 - e0));
        return t * t * (3 - 2 * t);
    }

    private static int blend(int a, int b, float f) {
        int aa = a >>> 24, ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int ba = b >>> 24, br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        return (Math.round(aa + (ba - aa) * f) << 24) | (Math.round(ar + (br - ar) * f) << 16)
                | (Math.round(ag + (bg - ag) * f) << 8) | Math.round(ab + (bb - ab) * f);
    }
}

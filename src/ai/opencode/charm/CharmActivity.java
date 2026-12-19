package ai.opencode.charm;

import android.Manifest;
import android.app.Activity;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * OpenCode Charm — lock-screen assistant activity.
 *
 * Shown over the keyguard (via the ASSIST intent or launcher). Draws a WebView
 * UI and bridges it to the Termux-hosted charmd HTTP daemon on 127.0.0.1:8765.
 */
public class CharmActivity extends Activity {
    private static final String TAG = "OpenCodeCharm";
    private static final String BRIDGE_JS_NAME = "CharmBridge";
    private static final int REQ_AUDIO = 4201;
    private static final int CONNECT_TIMEOUT_MS = 4000;
    private static final int CHAT_READ_TIMEOUT_MS = 250000;
    private static final int MAX_MESSAGE_CHARS = 4000;
    private static final String PREF_VOICE_NAME = "ttsVoiceName";
    private static final String PREF_SPEECH_RATE = "ttsRate";
    private static final String PREF_SPEECH_PITCH = "ttsPitch";

    private WebView webView;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService controlIo = Executors.newSingleThreadExecutor();
    private final ExecutorService chatIo = Executors.newSingleThreadExecutor();
    private final ArrayDeque<String> pendingJs = new ArrayDeque<>();

    private volatile boolean destroyed = false;
    private boolean pageReady = false;

    // Voice + state
    private volatile boolean awaitingReply = false;
    private volatile boolean voiceEnabled = true;
    private volatile boolean ttsReady = false;
    private volatile boolean ttsFailed = false;
    private volatile boolean isListening = false;
    private boolean stopRequested = false;
    private long listenStartedAt = 0L;
    private boolean recognitionAvailable = false;
    private boolean receiverRegistered = false;

    private SpeechRecognizer recognizer;
    private TextToSpeech tts;
    private int utteranceCounter = 0;
    private volatile String currentUtteranceId = null;
    private volatile String selectedVoiceName = "";
    private volatile float speechRate = 1.0f;
    private volatile float speechPitch = 1.0f;
    private volatile String lastHealthDetail = "not checked yet";
    private SharedPreferences prefs;
    private KeyguardManager keyguardManager;

    // Named inner classes (not field-initialized anonymous classes): old d8
    // crashes on javac's EnclosingMethod method_index=0 for those.
    private class StopRunnable implements Runnable {
        @Override
        public void run() {
            if (!isListening || recognizer == null) return;
            stopRequested = true;
            try {
                recognizer.stopListening();
            } catch (Exception e) {
                Log.w(TAG, "stopListening failed", e);
            }
        }
    }

    private class UnlockReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && Intent.ACTION_USER_PRESENT.equals(intent.getAction())) {
                notifyLockChangedOnMain();
            }
        }
    }

    private final Runnable stopRunnable = new StopRunnable();
    private final BroadcastReceiver unlockReceiver = new UnlockReceiver();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        prefs = getSharedPreferences("charm", MODE_PRIVATE);
        voiceEnabled = prefs.getBoolean("voice", true);
        selectedVoiceName = prefs.getString(PREF_VOICE_NAME, "");
        if (selectedVoiceName == null) selectedVoiceName = "";
        speechRate = clampFloat(prefs.getFloat(PREF_SPEECH_RATE, 1.0f), 0.5f, 1.5f);
        speechPitch = clampFloat(prefs.getFloat(PREF_SPEECH_PITCH, 1.0f), 0.5f, 1.5f);
        keyguardManager = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);

        // Stand on top of the lock screen without unlocking the device.
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                            | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        try {
            View decor = getWindow().getDecorView();
            int flags = decor.getSystemUiVisibility();
            flags &= ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            decor.setSystemUiVisibility(flags);
        } catch (Exception ignored) {
        }

        setupWebView();
        setupSpeech();
        setupTts();
    }

    private void setupWebView() {
        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setTextZoom(100);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);

        webView.addJavascriptInterface(new Bridge(), BRIDGE_JS_NAME);
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageReady = true;
                while (!pendingJs.isEmpty()) {
                    String js = pendingJs.removeFirst();
                    try {
                        view.evaluateJavascript(js, null);
                    } catch (Exception e) {
                        Log.w(TAG, "pending js failed", e);
                    }
                }
                notifyLockChangedOnMain();
                checkHealth();
            }
        });
        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    private void setupSpeech() {
        try {
            recognitionAvailable = SpeechRecognizer.isRecognitionAvailable(this);
            if (recognitionAvailable) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(this);
                recognizer.setRecognitionListener(new RecognitionListener() {
                    @Override
                    public void onReadyForSpeech(Bundle params) {
                        if (isListening) notifyStateOnMain("listening", "I'm listening…");
                    }

                    @Override
                    public void onBeginningOfSpeech() {
                        if (isListening) notifyStateOnMain("listening", "");
                    }

                    @Override
                    public void onRmsChanged(float rmsdB) {
                    }

                    @Override
                    public void onBufferReceived(byte[] buffer) {
                    }

                    @Override
                    public void onEndOfSpeech() {
                    }

                    @Override
                    public void onError(int error) {
                        if (!isListening) return;
                        isListening = false;
                        stopRequested = false;
                        callJs("onSpeechError", quote(friendlySpeechError(error)));
                    }

                    @Override
                    public void onResults(Bundle results) {
                        if (!isListening) return;
                        isListening = false;
                        stopRequested = false;
                        ArrayList<String> list = results == null
                                ? null
                                : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        String text = (list != null && !list.isEmpty() && list.get(0) != null)
                                ? list.get(0).trim()
                                : "";
                        if (!text.isEmpty()) {
                            callJs("onSpeechResult", quote(text));
                        } else {
                            callJs("onSpeechError", quote("Didn't catch that — hold the mic and try again."));
                        }
                    }

                    @Override
                    public void onPartialResults(Bundle partialResults) {
                        if (!isListening || partialResults == null) return;
                        ArrayList<String> list = partialResults.getStringArrayList(
                                SpeechRecognizer.RESULTS_RECOGNITION);
                        if (list != null && !list.isEmpty() && list.get(0) != null) {
                            String partial = list.get(0);
                            if (!partial.trim().isEmpty()) {
                                callJs("onPartial", quote(partial));
                            }
                        }
                    }

                    @Override
                    public void onEvent(int eventType, Bundle params) {
                    }
                });
            }
        } catch (Exception e) {
            Log.w(TAG, "Speech setup failed", e);
            recognitionAvailable = false;
        }
    }

    private void setupTts() {
        try {
            tts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            if (status != TextToSpeech.SUCCESS || tts == null) {
                                ttsFailed = true;
                                ttsReady = false;
                                callJs("onTtsReady", "false");
                                return;
                            }
                            int langResult;
                            try {
                                langResult = tts.setLanguage(Locale.getDefault());
                                if (langResult == TextToSpeech.LANG_MISSING_DATA
                                        || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                                    langResult = tts.setLanguage(Locale.US);
                                }
                                if (langResult == TextToSpeech.LANG_MISSING_DATA
                                        || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                                    ttsFailed = true;
                                    ttsReady = false;
                                    callJs("onTtsReady", "false");
                                    return;
                                }
                                tts.setAudioAttributes(new AudioAttributes.Builder()
                                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                        .build());
                                applyVoiceSettings();
                                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                                    @Override
                                    public void onStart(String utteranceId) {
                                        main.post(new Runnable() {
                                            @Override
                                            public void run() {
                                                if (destroyed || isListening) return;
                                                if (utteranceId != null && utteranceId.equals(currentUtteranceId)) {
                                                    notifyStateOnMain("speaking", "");
                                                }
                                            }
                                        });
                                    }

                                    @Override
                                    public void onDone(String utteranceId) {
                                        handleTtsFinished(utteranceId);
                                    }

                                    @Override
                                    public void onError(String utteranceId) {
                                        handleTtsFinished(utteranceId);
                                    }

                                    @Override
                                    public void onStop(String utteranceId, boolean interrupted) {
                                        if (utteranceId == null || !utteranceId.equals(currentUtteranceId)) return;
                                        main.post(new Runnable() {
                                            @Override
                                            public void run() {
                                                if (utteranceId.equals(currentUtteranceId)) currentUtteranceId = null;
                                            }
                                        });
                                    }
                                });
                                ttsReady = true;
                                ttsFailed = false;
                                callJs("onTtsReady", "true");
                            } catch (Exception e) {
                                Log.w(TAG, "TTS init failed", e);
                                ttsFailed = true;
                                ttsReady = false;
                                callJs("onTtsReady", "false");
                            }
                        }
                    });
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "TTS create failed", e);
            ttsFailed = true;
            ttsReady = false;
        }
    }

    // Pick a natural-sounding engine voice instead of accepting whatever the
    // system default happens to be. Users can override it from the voice sheet.
    private void applyVoiceSettings() {
        if (tts == null) return;
        try {
            tts.setSpeechRate(speechRate);
            tts.setPitch(speechPitch);
        } catch (Exception e) {
            Log.w(TAG, "TTS rate/pitch failed", e);
        }

        Set<Voice> voices;
        try {
            voices = tts.getVoices();
        } catch (Exception e) {
            voices = null;
        }
        if (voices == null || voices.isEmpty()) return;

        Voice chosen = null;
        if (selectedVoiceName != null && !selectedVoiceName.isEmpty()) {
            for (Voice v : voices) {
                if (v != null && selectedVoiceName.equals(v.getName())) {
                    chosen = v;
                    break;
                }
            }
        }
        if (chosen == null) chosen = pickRecommendedVoice(voices);
        if (chosen == null) return;

        try {
            Voice previous = tts.getVoice();
            if (tts.setVoice(chosen) == TextToSpeech.ERROR && previous != null) {
                tts.setVoice(previous);
            }
        } catch (Exception e) {
            Log.w(TAG, "TTS voice select failed", e);
        }
    }

    private Voice pickRecommendedVoice(Set<Voice> voices) {
        Locale wanted = Locale.getDefault();
        Voice best = pickRecommendedVoice(voices, wanted, true);
        if (best == null) best = pickRecommendedVoice(voices, wanted, false);
        return best;
    }

    private Voice pickRecommendedVoice(Set<Voice> voices, Locale wanted, boolean requireLanguage) {
        Voice best = null;
        int bestScore = Integer.MIN_VALUE;
        for (Voice v : voices) {
            if (v == null || v.getLocale() == null) continue;
            boolean sameLanguage = wanted != null
                    && wanted.getLanguage() != null
                    && wanted.getLanguage().equalsIgnoreCase(v.getLocale().getLanguage());
            if (requireLanguage && !sameLanguage) continue;

            int score = 0;
            if (v.getQuality() == Voice.QUALITY_HIGH) score += 120;
            else if (v.getQuality() == Voice.QUALITY_NORMAL) score += 70;
            else score += 20;

            if (v.getLatency() == Voice.LATENCY_LOW) score += 35;
            else if (v.getLatency() == Voice.LATENCY_NORMAL) score += 18;

            if (v.isNetworkConnectionRequired()) score -= 45;
            if (sameLanguage) score += 40;
            String country = v.getLocale().getCountry();
            if (wanted != null && country != null && !country.isEmpty()
                    && country.equalsIgnoreCase(wanted.getCountry())) {
                score += 25;
            }

            String name = v.getName() == null ? "" : v.getName().toLowerCase(Locale.US);
            if (name.contains("wavenet") || name.contains("neural")
                    || name.contains("studio") || name.contains("premium")) {
                score += 110;
            }
            if (name.contains("google")) score += 30;
            if (name.contains("standard")) score += 12;
            if (name.contains("female") || name.endsWith("-f") || name.endsWith(" f")) {
                score += 18;
            }

            if (score > bestScore) {
                bestScore = score;
                best = v;
            }
        }
        return best;
    }

    private String voiceOptionsJson() {
        JSONObject out = new JSONObject();
        JSONArray list = new JSONArray();
        try {
            out.put("ready", ttsReady);
            out.put("selected", selectedVoiceName == null ? "" : selectedVoiceName);
            out.put("rate", speechRate);
            out.put("pitch", speechPitch);
            Set<Voice> voices = tts == null ? null : tts.getVoices();
            if (voices != null) {
                for (Voice v : voices) {
                    if (v == null || v.getName() == null) continue;
                    JSONObject item = new JSONObject();
                    item.put("name", v.getName());
                    item.put("locale", v.getLocale() == null ? "" : v.getLocale().toLanguageTag());
                    item.put("quality", qualityLabel(v.getQuality()));
                    item.put("latency", latencyLabel(v.getLatency()));
                    item.put("network", v.isNetworkConnectionRequired());
                    item.put("label", friendlyVoiceLabel(v));
                    list.put(item);
                }
            }
            out.put("voices", list);
        } catch (Exception e) {
            Log.w(TAG, "voiceOptionsJson failed", e);
        }
        return out.toString();
    }

    private static String friendlyVoiceLabel(Voice v) {
        String locale = v.getLocale() == null ? "" : v.getLocale().toLanguageTag();
        String quality = qualityLabel(v.getQuality());
        String net = v.isNetworkConnectionRequired() ? "online" : "offline";
        String name = v.getName() == null ? "" : v.getName();
        return locale + "  ·  " + quality + "  ·  " + net + "  ·  " + name;
    }

    private static String qualityLabel(int quality) {
        if (quality == Voice.QUALITY_HIGH) return "high";
        if (quality == Voice.QUALITY_NORMAL) return "normal";
        return "low";
    }

    private static String latencyLabel(int latency) {
        if (latency == Voice.LATENCY_LOW) return "low";
        if (latency == Voice.LATENCY_NORMAL) return "normal";
        return "high";
    }

    private static float clampFloat(float value, float min, float max) {
        if (Float.isNaN(value)) return 1.0f;
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    private void handleTtsFinished(String utteranceId) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed || utteranceId == null || !utteranceId.equals(currentUtteranceId)) return;
                currentUtteranceId = null;
                if (!awaitingReply && !isListening) {
                    notifyStateOnMain("idle", "");
                }
            }
        });
    }

    private String friendlySpeechError(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_AUDIO:
                return "Audio hiccup — check the microphone and try again.";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return "Microphone permission is needed. Allow it, then hold the mic again.";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                return "Speech recognition needs a network connection. You can type instead.";
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                return "Didn't catch that — hold the mic and try again.";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                return "Speech recognizer is busy — try again in a moment.";
            case SpeechRecognizer.ERROR_SERVER:
                return "Speech recognition hiccuped — try again or type instead.";
            case SpeechRecognizer.ERROR_CLIENT:
                return "Speech recognizer hiccuped — try again.";
            default:
                return "Speech recognition didn't work (" + error + ") — try typing instead.";
        }
    }

    private boolean isLockedNow() {
        try {
            return keyguardManager != null && keyguardManager.isDeviceLocked();
        } catch (Exception e) {
            return true; // fail safe: assume locked
        }
    }

    // ---------------------------------------------------------------------
    // JS bridge (called on WebView's JavaBridge thread)
    // ---------------------------------------------------------------------
    private class Bridge {
        @JavascriptInterface
        public String getInitialState() {
            try {
                JSONObject o = new JSONObject();
                o.put("locked", isLockedNow());
                o.put("voiceEnabled", voiceEnabled);
                o.put("speechAvailable", recognitionAvailable);
                o.put("ttsReady", ttsReady);
                o.put("ttsFailed", ttsFailed);
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void sendMessage(String message) {
            final String msg = message == null ? "" : message.trim();
            if (msg.isEmpty()) return;
            final boolean locked = isLockedNow();
            awaitingReply = true;
            stopTtsOnMain();
            chatIo.execute(new Runnable() {
                @Override
                public void run() {
                    String result;
                    if (msg.length() > MAX_MESSAGE_CHARS) {
                        result = errorJson("That message is too long — keep it under 4000 characters.");
                    } else {
                        try {
                            JSONObject body = new JSONObject();
                            body.put("message", msg);
                            body.put("locked", locked);
                            HttpResult r = request("POST", "/chat", body.toString(),
                                    CONNECT_TIMEOUT_MS, CHAT_READ_TIMEOUT_MS);
                            if (r.code == 200) {
                                try {
                                    new JSONObject(r.body);
                                    result = r.body;
                                } catch (Exception e) {
                                    result = errorJson("My backend sent a response I couldn't read.");
                                }
                            } else if (r.code == 401) {
                                result = errorJson("Charm backend rejected the token. Rebuild and reinstall the app, or check the token file.");
                            } else if (r.code == -1) {
                                result = errorJson("My brain took too long to answer. Is charmd still running?");
                            } else {
                                result = errorJson("I couldn't reach charmd on this phone. Start it in Termux with: ~/opencode-charm/charm-up.sh start");
                            }
                        } catch (Exception e) {
                            result = errorJson("Couldn't send that: " + e.getMessage());
                        }
                    }
                    awaitingReply = false;
                    callJs("onReply", quote(result));
                }
            });
        }

        @JavascriptInterface
        public void newSession() {
            final boolean locked = isLockedNow();
            stopTtsOnMain();
            controlIo.execute(new Runnable() {
                @Override
                public void run() {
                    String result;
                    try {
                        JSONObject body = new JSONObject();
                        body.put("locked", locked);
                        HttpResult r = request("POST", "/new", body.toString(), CONNECT_TIMEOUT_MS, 15000);
                        if (r.code == 200) {
                            try {
                                new JSONObject(r.body);
                                result = r.body;
                            } catch (Exception e) {
                                result = errorJson("Backend sent an unreadable reply.");
                            }
                        } else if (r.code == 401) {
                            result = errorJson("Charm backend rejected the token.");
                        } else {
                            result = errorJson("Couldn't reach charmd to start a new chat.");
                        }
                    } catch (Exception e) {
                        result = errorJson("Couldn't start a new chat: " + e.getMessage());
                    }
                    callJs("onSessionReset", quote(result));
                }
            });
        }

        @JavascriptInterface
        public void checkHealth() {
            CharmActivity.this.checkHealth();
        }

        @JavascriptInterface
        public void startListening() {
            main.post(new Runnable() {
                @Override
                public void run() {
                    startListeningInternal();
                }
            });
        }

        @JavascriptInterface
        public void stopListening() {
            main.post(new Runnable() {
                @Override
                public void run() {
                    stopListeningInternal();
                }
            });
        }

        @JavascriptInterface
        public void speak(String text) {
            final String t = text == null ? "" : text;
            main.post(new Runnable() {
                @Override
                public void run() {
                    speakInternal(t);
                }
            });
        }

        @JavascriptInterface
        public void stopSpeaking() {
            stopTtsOnMain();
        }

        @JavascriptInterface
        public String getHealthDebug() {
            return lastHealthDetail == null ? "" : lastHealthDetail;
        }

        @JavascriptInterface
        public String getVoiceOptions() {
            return voiceOptionsJson();
        }

        @JavascriptInterface
        public void setVoiceOption(final String name) {
            selectedVoiceName = name == null ? "" : name;
            try {
                prefs.edit().putString(PREF_VOICE_NAME, selectedVoiceName).apply();
            } catch (Exception ignored) {
            }
            main.post(new Runnable() {
                @Override
                public void run() {
                    applyVoiceSettings();
                }
            });
        }

        @JavascriptInterface
        public void setSpeechRate(final double rate) {
            speechRate = clampFloat((float) rate, 0.5f, 1.5f);
            try {
                prefs.edit().putFloat(PREF_SPEECH_RATE, speechRate).apply();
            } catch (Exception ignored) {
            }
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (tts != null) {
                        try { tts.setSpeechRate(speechRate); } catch (Exception ignored) {}
                    }
                }
            });
        }

        @JavascriptInterface
        public void setSpeechPitch(final double pitch) {
            speechPitch = clampFloat((float) pitch, 0.5f, 1.5f);
            try {
                prefs.edit().putFloat(PREF_SPEECH_PITCH, speechPitch).apply();
            } catch (Exception ignored) {
            }
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (tts != null) {
                        try { tts.setPitch(speechPitch); } catch (Exception ignored) {}
                    }
                }
            });
        }

        @JavascriptInterface
        public void resetVoiceSettings() {
            selectedVoiceName = "";
            speechRate = 1.0f;
            speechPitch = 1.0f;
            try {
                prefs.edit()
                        .putString(PREF_VOICE_NAME, "")
                        .putFloat(PREF_SPEECH_RATE, 1.0f)
                        .putFloat(PREF_SPEECH_PITCH, 1.0f)
                        .apply();
            } catch (Exception ignored) {
            }
            main.post(new Runnable() {
                @Override
                public void run() {
                    applyVoiceSettings();
                }
            });
        }

        @JavascriptInterface
        public void setVoiceEnabled(boolean enabled) {
            voiceEnabled = enabled;
            try {
                prefs.edit().putBoolean("voice", enabled).apply();
            } catch (Exception ignored) {
            }
            if (!enabled) stopTtsOnMain();
        }

        @JavascriptInterface
        public void closeCharm() {
            main.post(new Runnable() {
                @Override
                public void run() {
                    finish();
                }
            });
        }
    }

    // ---------------------------------------------------------------------
    // Speech / TTS internals (must run on main thread unless noted)
    // ---------------------------------------------------------------------
    private void startListeningInternal() {
        if (destroyed || awaitingReply) return;
        if (!recognitionAvailable || recognizer == null) {
            callJs("onSpeechError", quote("Speech recognition isn't available on this phone. Type your message instead."));
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
            } catch (Exception e) {
                Log.w(TAG, "requestPermissions failed", e);
            }
            callJs("onSpeechError", quote("Microphone permission needed. Allow it, then hold the mic again."));
            return;
        }
        stopTtsOnMain();
        if (isListening) {
            try {
                recognizer.cancel();
            } catch (Exception ignored) {
            }
        }
        isListening = true;
        stopRequested = false;
        listenStartedAt = SystemClock.uptimeMillis();
        try {
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag());
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
            recognizer.startListening(intent);
            notifyStateOnMain("listening", "");
        } catch (Exception e) {
            isListening = false;
            callJs("onSpeechError", quote("Couldn't start listening. Try typing instead."));
        }
    }

    private void stopListeningInternal() {
        if (!isListening || recognizer == null) return;
        long elapsed = SystemClock.uptimeMillis() - listenStartedAt;
        long delay = Math.max(0L, 450L - elapsed);
        main.removeCallbacks(stopRunnable);
        if (delay > 0L) {
            main.postDelayed(stopRunnable, delay);
        } else {
            stopRunnable.run();
        }
    }

    private void stopTtsOnMain() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    stopTtsOnMain();
                }
            });
            return;
        }
        currentUtteranceId = null;
        if (tts != null && ttsReady) {
            try {
                tts.stop();
            } catch (Exception ignored) {
            }
        }
    }

    private void speakInternal(String text) {
        if (destroyed || !ttsReady || tts == null || text == null) return;
        String clean = sanitizeForSpeech(text);
        if (clean.isEmpty()) return;
        currentUtteranceId = "charm-" + (++utteranceCounter);
        Bundle params = new Bundle();
        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f);
        int res = tts.speak(clean, TextToSpeech.QUEUE_FLUSH, params, currentUtteranceId);
        if (res == TextToSpeech.ERROR) {
            currentUtteranceId = null;
            notifyStateOnMain("idle", "");
        }
    }

    private static String sanitizeForSpeech(String text) {
        if (text == null) return "";
        String s = text;
        s = s.replaceAll("```[\\s\\S]*?```", " code block omitted. ");
        s = s.replaceAll("`([^`]*)`", "$1");
        s = s.replaceAll("\\[([^\\]]*)\\]\\([^)]*\\)", "$1");
        s = s.replaceAll("[*_#>|~]", " ");
        s = s.replaceAll("(?m)^\\s*[-+]\\s+", " ");
        s = s.replaceAll("\\s+", " ").trim();
        if (s.length() > 1500) {
            s = s.substring(0, 1500) + "…";
        }
        return s;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_AUDIO) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            callJs("onPermissionResult", granted ? "true" : "false");
        }
    }

    // ---------------------------------------------------------------------
    // HTTP client
    // ---------------------------------------------------------------------
    private static class HttpResult {
        final int code;
        final String body;

        HttpResult(int code, String body) {
            this.code = code;
            this.body = body == null ? "" : body;
        }
    }

    private HttpResult request(String method, String path, String body, int connectTimeoutMs, int readTimeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://127.0.0.1:" + BuildConfig.BRIDGE_PORT + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("X-Charm-Token", BuildConfig.BRIDGE_TOKEN);
            if (body != null) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = conn.getOutputStream();
                try {
                    os.write(bytes);
                } finally {
                    os.close();
                }
            }
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (is != null) {
                BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                try {
                    char[] buf = new char[4096];
                    int n;
                    while ((n = br.read(buf)) != -1) {
                        sb.append(buf, 0, n);
                    }
                } finally {
                    br.close();
                }
            }
            return new HttpResult(code, sb.toString());
        } catch (SocketTimeoutException e) {
            return new HttpResult(-1, "");
        } catch (Exception e) {
            Log.w(TAG, "HTTP " + method + " " + path + " failed: " + e.getMessage());
            return new HttpResult(-2, String.valueOf(e.getMessage()));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void checkHealth() {
        controlIo.execute(new Runnable() {
            @Override
            public void run() {
                HttpResult r = request("GET", "/health", null, 2500, 4000);
                boolean ok = false;
                if (r.code == 200) {
                    try {
                        JSONObject o = new JSONObject(r.body);
                        ok = o.optBoolean("ok", false);
                    } catch (Exception ignored) {
                    }
                }
                String detail;
                if (ok) {
                    detail = "online";
                } else if (r.code == 401) {
                    detail = "token";
                } else if (r.code == -1) {
                    detail = "timeout";
                } else if (r.code == -2) {
                    detail = "error: " + r.body;
                } else {
                    detail = "http " + r.code;
                }
                lastHealthDetail = detail;
                callJs("onHealth", ok ? "true" : "false", quote(detail));
            }
        });
    }

    private static String errorJson(String message) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("reply", message);
            return o.toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"reply\":\"Something went wrong.\"}";
        }
    }

    // ---------------------------------------------------------------------
    // JS plumbing (any thread)
    // ---------------------------------------------------------------------
    private static String quote(String s) {
        return JSONObject.quote(s == null ? "" : s);
    }

    private void callJs(String method, String... jsArgs) {
        StringBuilder sb = new StringBuilder();
        sb.append("window.Charm && window.Charm.").append(method).append("(");
        for (int i = 0; i < jsArgs.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(jsArgs[i]);
        }
        sb.append(");");
        evalJs(sb.toString());
    }

    private void evalJs(final String js) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                if (!pageReady) {
                    if (pendingJs.size() < 60) pendingJs.addLast(js);
                    return;
                }
                try {
                    webView.evaluateJavascript(js, null);
                } catch (Exception e) {
                    Log.w(TAG, "evaluateJavascript failed", e);
                }
            }
        });
    }

    private void notifyStateOnMain(final String state, final String text) {
        // Already on main in most call sites; evaluateJavascript is posted from any thread.
        callJs("onState", quote(state), quote(text));
    }

    private void notifyLockChangedOnMain() {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!destroyed) {
                    callJs("onLockChanged", isLockedNow() ? "true" : "false");
                }
            }
        });
    }

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------
    private void registerUnlockReceiver() {
        if (receiverRegistered) return;
        try {
            registerReceiver(unlockReceiver, new IntentFilter(Intent.ACTION_USER_PRESENT));
            receiverRegistered = true;
        } catch (Exception e) {
            Log.w(TAG, "registerReceiver failed", e);
        }
    }

    private void unregisterUnlockReceiver() {
        if (!receiverRegistered) return;
        try {
            unregisterReceiver(unlockReceiver);
        } catch (Exception ignored) {
        }
        receiverRegistered = false;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        notifyLockChangedOnMain();
        checkHealth();
    }

    @Override
    protected void onResume() {
        super.onResume();
        registerUnlockReceiver();
        notifyLockChangedOnMain();
        checkHealth();
    }

    @Override
    protected void onPause() {
        super.onPause();
        unregisterUnlockReceiver();
    }

    @Override
    public void onBackPressed() {
        finish();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        unregisterUnlockReceiver();
        main.removeCallbacksAndMessages(null);
        if (isListening && recognizer != null) {
            try {
                recognizer.cancel();
            } catch (Exception ignored) {
            }
        }
        isListening = false;
        if (recognizer != null) {
            try {
                recognizer.destroy();
            } catch (Exception ignored) {
            }
            recognizer = null;
        }
        if (tts != null) {
            try {
                tts.stop();
                tts.shutdown();
            } catch (Exception ignored) {
            }
            tts = null;
        }
        controlIo.shutdownNow();
        chatIo.shutdownNow();
        if (webView != null) {
            try {
                webView.removeJavascriptInterface(BRIDGE_JS_NAME);
                webView.stopLoading();
                webView.destroy();
            } catch (Exception ignored) {
            }
            webView = null;
        }
        super.onDestroy();
    }
}

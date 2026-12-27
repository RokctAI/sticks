package com.app.demo

import android.util.Base64
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Hears an online meeting that is open in our own page. Android lets no app
 * hear another app's call, but this call is ours: it plays in a web view of
 * this app. A small script, put in before the page's own, listens along to
 * what the page plays (the other people) and to the microphone the page was
 * given (the person here, silent while muted), and hands it over as sound.
 */
object SticksMeetingPage {
    val possible get() = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)

    /** [origins]: the only sites the script is put in, such as "https://meet.google.com". */
    fun listen(page: WebView, origins: Set<String>, sound: (ByteArray) -> Unit) {
        WebViewCompat.addWebMessageListener(page, "sticksEars", origins) { _, message, _, _, _ ->
            // As text: phones have carried sound as it is only since 2023 (web view 116).
            message.data?.let { sound(Base64.decode(it, Base64.DEFAULT)) }
        }
        WebViewCompat.addDocumentStartJavaScript(page, SCRIPT, origins)
    }

    private const val SCRIPT = """
(() => {
  if (window.__sticksEars || !window.sticksEars || !window.AudioContext) return;
  window.__sticksEars = true;
  const connect = AudioNode.prototype.connect;
  let ctx, mix, rest = 0;
  const open = () => {
    if (ctx) return;
    ctx = new AudioContext();
    mix = ctx.createGain();
    const out = ctx.createScriptProcessor(4096, 1, 1);
    const step = ctx.sampleRate / 16000;
    out.onaudioprocess = (e) => {
      const from = e.inputBuffer.getChannelData(0);
      const to = new Int16Array(Math.ceil((from.length - rest) / step));
      let n = 0, at = rest;
      for (; at < from.length; at += step) {
        const a = Math.floor(at), b = Math.min(a + Math.max(1, Math.floor(step)), from.length);
        let sum = 0;
        for (let i = a; i < b; i++) sum += from[i];
        to[n++] = Math.max(-1, Math.min(1, sum / (b - a))) * 32767;
      }
      rest = at - from.length;
      let text = '';
      for (const b of new Uint8Array(to.buffer, 0, n * 2)) text += String.fromCharCode(b);
      window.sticksEars.postMessage(btoa(text));
    };
    connect.call(mix, out);
    connect.call(out, ctx.destination);
  };
  const heard = new WeakSet();
  const hear = (stream) => {
    for (const track of stream.getAudioTracks()) {
      if (heard.has(track)) continue;
      heard.add(track);
      open();
      if (ctx.state !== 'running') ctx.resume();
      connect.call(ctx.createMediaStreamSource(new MediaStream([track])), mix);
    }
  };
  const PC = window.RTCPeerConnection;
  if (PC) {
    const Ours = class RTCPeerConnection extends PC {
      constructor(...a) {
        super(...a);
        this.addEventListener('track', (e) => { if (e.track.kind === 'audio') hear(new MediaStream([e.track])); });
      }
    };
    window.RTCPeerConnection = Ours;
    if (window.webkitRTCPeerConnection) window.webkitRTCPeerConnection = Ours;
  }
  const md = navigator.mediaDevices;
  if (md && md.getUserMedia) {
    const ask = md.getUserMedia.bind(md);
    md.getUserMedia = async (c) => { const s = await ask(c); try { hear(s); } catch (_) {} return s; };
  }
  const taps = new WeakMap();
  AudioNode.prototype.connect = function (to, ...more) {
    if (to instanceof AudioDestinationNode && this.context !== ctx && this.context.createMediaStreamDestination) {
      let tap = taps.get(this.context);
      if (!tap) {
        tap = this.context.createMediaStreamDestination();
        taps.set(this.context, tap);
        hear(tap.stream);
      }
      connect.call(this, tap);
    }
    return connect.call(this, to, ...more);
  };
})();
"""
}

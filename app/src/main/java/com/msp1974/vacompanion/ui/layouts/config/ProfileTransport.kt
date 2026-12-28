package com.msp1974.vacompanion.ui.layouts.config

import android.net.Uri
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import com.msp1974.vacompanion.ui.VAViewModel
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

// One short-lived message port per request. Use the existing authenticated dashboard connection.
// No token access, external browser, service selector, queued Wyoming setting or retry.
internal suspend fun profileRequest(vm: VAViewModel, payload: JSONObject): JSONObject =
    withContext(Dispatchers.Main.immediate) {
        val page = checkNotNull(vm.profilePage.get())
        val base = vm.deviceManager.authenticationManager.getBaseUrl()
        val uri = Uri.parse(base.toString())
        check(uri.scheme in listOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null)
        val origin = Uri.Builder().scheme(uri.scheme).encodedAuthority(uri.encodedAuthority).build()
        val path = page.url
        fun connected(): Boolean {
            val state = vm.vacaState.value
            val current = Uri.parse(page.url ?: return false)
            return state.showMenu && state.satelliteRunning && !state.screenBlank &&
                page.isShown && vm.profilePage.get() === page && page.url == path &&
                vm.deviceManager.authenticationManager.getBaseUrl().toString() == base.toString() &&
                current.scheme == uri.scheme && current.userInfo == null &&
                current.host.equals(uri.host, ignoreCase = true) &&
                (if (current.port == -1) base.defaultPort else current.port) ==
                    (if (base.port == -1) base.defaultPort else base.port)
        }
        check(connected())
        val id = UUID.randomUUID().toString()
        val reply = CompletableDeferred<String>()
        val ports = page.createWebMessageChannel()
        var transferred = false
        try {
            withTimeout(8000L) {
                ports[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(port: WebMessagePort, message: WebMessage) {
                        reply.complete(message.data.orEmpty())
                    }
                })
                val ready = CompletableDeferred<Boolean>()
                page.evaluateJavascript(profileReceiver(id)) { ready.complete(it == "true") }
                check(ready.await() && connected())
                val message = WebMessage(
                    JSONObject().put("id", id).put("body", payload).toString(), arrayOf(ports[1])
                )
                page.postWebMessage(message, origin)
                transferred = true
                val text = reply.await()
                check(connected() && text.length in 1..2048)
                JSONObject(text)
            }
        } finally {
            ports[0].close()
            if (!transferred) ports[1].close()
        }
    }

// Only the generated UUID enters the script. The fixed command and arguments go over
// the dashboard's live HA connection. Do not pass through arbitrary command names.
private fun profileReceiver(id: String) = """
    (() => {
      const session = () => document.querySelector('home-assistant')?.hass;
      const first = session()?.connection;
      if (!first?.connected) return false;
      const receive = async event => {
        if (event.ports.length !== 1 || typeof event.data !== 'string') return;
        let message;
        try { message = JSON.parse(event.data); } catch { return; }
        if (message?.id !== '$id') return;
        removeEventListener('message', receive);
        clearTimeout(expire);
        const port = event.ports[0];
        try {
          const hass = session();
          if (hass?.connection !== first || !first.connected) throw Error();
          const {room, op, values, revision} = message.body;
          // The server independently checks role and entity permissions under its edit lock.
          if (op !== 'get' && hass.user?.is_admin !== true) throw Error();
          const response = await hass.callWS({
            type: 'jarvis_live_hearing/room_profile', room, op, values, revision
          });
          port.postMessage(JSON.stringify({
            ...response, can_edit: hass.user?.is_admin === true && response.can_edit === true
          }));
        } catch {
          port.postMessage('{"error":true}');
        } finally {
          port.close();
        }
      };
      const expire = setTimeout(() => removeEventListener('message', receive), 8000);
      addEventListener('message', receive);
      return true;
    })()
""".trimIndent()

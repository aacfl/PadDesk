package {{PACKAGE}};

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.os.RemoteCallbackList;
import android.os.RemoteException;

import com.paddesk.plugin.IPadDeskPlugin;
import com.paddesk.plugin.IPadDeskPluginCallback;

import org.json.JSONArray;
import org.json.JSONObject;

/** PadDesk 插件服务模板：实现 ABI 基础方法，按需扩展能力。 */
public class PluginService extends Service {
    private static final String CAP_ECHO = "example.echo";

    private final RemoteCallbackList<IPadDeskPluginCallback> callbacks = new RemoteCallbackList<>();

    private final IPadDeskPlugin.Stub binder = new IPadDeskPlugin.Stub() {
        @Override
        public String ping() {
            return okJson().toString();
        }

        @Override
        public String getCapabilities() {
            try {
                JSONArray caps = new JSONArray();
                JSONObject cap = new JSONObject();
                cap.put("id", CAP_ECHO);
                cap.put("version", "1.0.0");
                caps.put(cap);
                JSONObject res = okJson();
                res.put("result", caps);
                return res.toString();
            } catch (Exception e) {
                return error("PAD-RUN-004", e.getMessage(), false).toString();
            }
        }

        @Override
        public String openSession(String capabilityId, String paramsJson) {
            if (!CAP_ECHO.equals(capabilityId)) {
                return error("PAD-CAP-001", "unknown capability", false).toString();
            }
            try {
                JSONObject result = new JSONObject();
                result.put("sessionId", "sess-" + System.currentTimeMillis());
                JSONObject res = okJson();
                res.put("result", result);
                return res.toString();
            } catch (Exception e) {
                return error("PAD-RUN-004", e.getMessage(), false).toString();
            }
        }

        @Override
        public String invoke(String sessionId, String method, String paramsJson) {
            if ("echo".equals(method)) {
                try {
                    JSONObject result = new JSONObject();
                    result.put("echo", paramsJson == null ? "" : paramsJson);
                    JSONObject res = okJson();
                    res.put("result", result);
                    return res.toString();
                } catch (Exception e) {
                    return error("PAD-RUN-004", e.getMessage(), false).toString();
                }
            }
            return error("PAD-CAP-001", "unknown method", false).toString();
        }

        @Override
        public void closeSession(String sessionId) {
            // 释放该会话占用的硬件资源
        }

        @Override
        public void registerCallback(IPadDeskPluginCallback callback) {
            if (callback != null) callbacks.register(callback);
        }

        @Override
        public void unregisterCallback(IPadDeskPluginCallback callback) {
            if (callback != null) callbacks.unregister(callback);
        }

        @Override
        public void shutdown() {
            callbacks.kill();
            stopSelf();
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        callbacks.kill();
        super.onDestroy();
    }

    private static JSONObject okJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            return o;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static JSONObject error(String code, String message, boolean retryable) {
        try {
            JSONObject err = new JSONObject();
            err.put("code", code);
            err.put("message", message == null ? "" : message);
            err.put("retryable", retryable);
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", err);
            return o;
        } catch (Exception e) {
            return new JSONObject();
        }
    }
}

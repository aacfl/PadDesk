// PadDesk Plugin ABI v1.0.0
package com.paddesk.plugin;

import com.paddesk.plugin.IPadDeskPluginCallback;

interface IPadDeskPlugin {
    String ping();
    String getCapabilities();
    String openSession(String capabilityId, String paramsJson);
    String invoke(String sessionId, String method, String paramsJson);
    void closeSession(String sessionId);
    void registerCallback(IPadDeskPluginCallback callback);
    void unregisterCallback(IPadDeskPluginCallback callback);
    void shutdown();
}

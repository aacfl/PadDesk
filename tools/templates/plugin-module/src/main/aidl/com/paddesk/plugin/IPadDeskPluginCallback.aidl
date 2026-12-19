// PadDesk Plugin ABI v1.0.0
package com.paddesk.plugin;

interface IPadDeskPluginCallback {
    void onEvent(String eventJson);
    void onError(String errorJson);
}

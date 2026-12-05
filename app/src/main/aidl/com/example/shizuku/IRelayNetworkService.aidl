package com.example.shizuku;

interface IRelayNetworkService {
    void destroy();
    int getUid();
    String runShellCommand(String command);
    String inspectNetworkInterfaces();
    String inspectRoutingTables();
    String applyExperimentalPolicyRoute(String p2pInterface, String wlanInterface);
}

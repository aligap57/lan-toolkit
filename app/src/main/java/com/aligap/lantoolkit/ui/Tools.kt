package com.aligap.lantoolkit.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.CallSplit

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.screens.*

enum class Category(val title: Int, val icon: ImageVector) {
    DISCOVERY(R.string.cat_discovery, Icons.Filled.Radar),
    SCAN(R.string.cat_scan, Icons.Filled.TravelExplore),
    WIFI(R.string.cat_wifi, Icons.Filled.Wifi),
    REMOTE(R.string.cat_remote, Icons.Filled.SettingsRemote),
    FILES(R.string.cat_files, Icons.Filled.FolderShared),
    SMART(R.string.cat_smart, Icons.Filled.Videocam),
    SECURITY(R.string.cat_security, Icons.Filled.Shield),
}

class Tool(val id: String, val cat: Category, val title: Int, val desc: Int, val icon: ImageVector, val keywords: String, val screen: @Composable (ToolArgs) -> Unit)

val TOOLS: List<Tool> = listOf(
    Tool("scan", Category.DISCOVERY, R.string.t_scan, R.string.d_scan, Icons.Filled.Radar, "arp ping sweep devices lan network scanner ip mac") { DevicesScreen(standalone = true) },
    Tool("ping", Category.DISCOVERY, R.string.t_ping, R.string.d_ping, Icons.Filled.NetworkPing, "icmp ping latency") { PingScreen(it) },
    Tool("latency", Category.DISCOVERY, R.string.t_latency, R.string.d_latency, Icons.Filled.Speed, "latency ping https tcp monitor live refresh pingtools cloudflare google github") { LatencyScreen(it) },
    Tool("mdns", Category.DISCOVERY, R.string.t_mdns, R.string.d_mdns, Icons.Filled.Hub, "mdns bonjour zeroconf dns-sd nsd avahi") { MdnsScreen(it) },
    Tool("ssdp", Category.DISCOVERY, R.string.t_ssdp, R.string.d_ssdp, Icons.Filled.Cast, "ssdp upnp igd router tv") { SsdpScreen(it) },
    Tool("netbios", Category.DISCOVERY, R.string.t_netbios, R.string.d_netbios, Icons.Filled.Computer, "netbios llmnr windows names smb workgroup") { NetbiosScreen(it) },
    Tool("wsd", Category.DISCOVERY, R.string.t_wsd, R.string.d_wsd, Icons.Filled.Print, "ws-discovery wsd printer onvif camera") { WsdScreen(it) },
    Tool("oui", Category.DISCOVERY, R.string.t_oui, R.string.d_oui, Icons.Filled.Badge, "mac vendor oui manufacturer lookup") { OuiScreen(it) },

    Tool("ports", Category.SCAN, R.string.t_ports, R.string.d_ports, Icons.Filled.Lan, "port scan tcp udp banner service nmap") { PortScanScreen(it) },
    Tool("trace", Category.SCAN, R.string.t_trace, R.string.d_trace, Icons.AutoMirrored.Filled.CallSplit, "traceroute tracert hops route") { TracerouteScreen(it) },
    Tool("geoping", Category.SCAN, R.string.t_geoping, R.string.d_geoping, Icons.Filled.Public, "geoping globalping world ping countries locations probes") { GeoPingScreen(it) },
    Tool("ipcalc", Category.SCAN, R.string.t_ipcalc, R.string.d_ipcalc, Icons.Filled.Calculate, "ip calculator subnet cidr netmask broadcast wildcard ipv4 ipv6 binary") { IpCalcScreen(it) },
    Tool("dns", Category.SCAN, R.string.t_dns, R.string.d_dns, Icons.Filled.Dns, "dns lookup dig nslookup mx txt aaaa records") { DnsScreen(it) },
    Tool("whois", Category.SCAN, R.string.t_whois, R.string.d_whois, Icons.Filled.Public, "whois domain registrar ip owner") { WhoisScreen(it) },
    Tool("snmp", Category.SCAN, R.string.t_snmp, R.string.d_snmp, Icons.Filled.Router, "snmp get walk mib oid community") { SnmpScreen(it) },
    Tool("netinfo", Category.SCAN, R.string.t_netinfo, R.string.d_netinfo, Icons.Filled.Info, "network info ip gateway dns public ip interfaces") { NetInfoScreen(it) },

    Tool("wifi", Category.WIFI, R.string.t_wifi, R.string.d_wifi, Icons.Filled.WifiFind, "wifi analyzer channel signal 2.4 5ghz graph") { WifiScreen(it) },
    Tool("lanspeed", Category.WIFI, R.string.t_lanspeed, R.string.d_lanspeed, Icons.Filled.SwapVert, "iperf lan speed throughput") { LanSpeedScreen(it) },
    Tool("netspeed", Category.WIFI, R.string.t_netspeed, R.string.d_netspeed, Icons.Filled.Speed, "internet speed test download upload ping") { NetSpeedScreen(it) },

    Tool("wol", Category.REMOTE, R.string.t_wol, R.string.d_wol, Icons.Filled.PowerSettingsNew, "wake on lan wol magic packet") { WolScreen(it) },
    Tool("ssh", Category.REMOTE, R.string.t_ssh, R.string.d_ssh, Icons.Filled.Terminal, "ssh terminal shell console") { TerminalScreen(it, "ssh") },
    Tool("telnet", Category.REMOTE, R.string.t_telnet, R.string.d_telnet, Icons.Filled.Keyboard, "telnet raw tcp netcat") { TerminalScreen(it, "telnet") },
    Tool("vnc", Category.REMOTE, R.string.t_vnc, R.string.d_vnc, Icons.Filled.DesktopWindows, "vnc rfb remote desktop viewer") { VncScreen(it) },
    Tool("rdp", Category.REMOTE, R.string.t_rdp, R.string.d_rdp, Icons.Filled.DesktopMac, "rdp remote desktop windows mstsc") { RdpScreen(it) },
    Tool("web", Category.REMOTE, R.string.t_web, R.string.d_web, Icons.Filled.Language, "web ui browser router admin http") { WebScreen(it) },

    Tool("filemanager", Category.FILES, R.string.t_filemanager, R.string.d_filemanager, Icons.Filled.SnippetFolder, "file manager explorer copy paste move phone storage smb ftp sftp webdav zip") { FileManagerScreen(it) },
    Tool("transfers", Category.FILES, R.string.fm_transfers, R.string.d_transfers, Icons.Filled.SwapVert, "transfer queue copy progress") { TransfersScreen(it) },
    Tool("smb", Category.FILES, R.string.t_smb, R.string.d_smb, Icons.Filled.FolderShared, "smb cifs windows share nas samba") { FileManagerScreen(it, "SMB") },
    Tool("ftp", Category.FILES, R.string.t_ftp, R.string.d_ftp, Icons.Filled.Folder, "ftp ftps sftp client") { FileManagerScreen(it, "FTP") },
    Tool("sftp", Category.FILES, R.string.t_sftp, R.string.d_sftp, Icons.Filled.FolderZip, "sftp ssh file transfer") { FileManagerScreen(it, "SFTP") },
    Tool("webdav", Category.FILES, R.string.t_webdav, R.string.d_webdav, Icons.Filled.Cloud, "webdav nextcloud owncloud") { FileManagerScreen(it, "WebDAV") },
    Tool("dlna", Category.FILES, R.string.t_dlna, R.string.d_dlna, Icons.Filled.VideoLibrary, "dlna upnp media server renderer cast") { DlnaScreen(it) },
    Tool("airplay", Category.FILES, R.string.t_airplay, R.string.d_airplay, Icons.Filled.Airplay, "airplay apple tv cast mirror uxplay raop") { AirPlayScreen(it) },
    Tool("licenses", Category.FILES, R.string.oss_title, R.string.oss_title, Icons.Filled.Info, "") { LicensesScreen(it) },
    Tool("playon", Category.FILES, R.string.t_playon, R.string.d_playon, Icons.Filled.Cast, "cast play on device dlna upnp tv renderer smart view screen mirroring miracast") { PlayOnScreen(it) },
    Tool("p2p", Category.FILES, R.string.t_p2p, R.string.d_p2p, Icons.Filled.SendToMobile, "wifi direct p2p file transfer") { WifiDirectScreen(it) },
    Tool("share", Category.FILES, R.string.t_share, R.string.d_share, Icons.Filled.Share, "http ftp server share files from phone") { ShareServerScreen(it) },

    Tool("mqtt", Category.SMART, R.string.t_mqtt, R.string.d_mqtt, Icons.Filled.Sensors, "mqtt broker publish subscribe home assistant") { MqttScreen(it) },
    Tool("coap", Category.SMART, R.string.t_coap, R.string.d_coap, Icons.Filled.DeviceHub, "coap iot constrained") { CoapScreen(it) },
    Tool("onvif", Category.SMART, R.string.t_onvif, R.string.d_onvif, Icons.Filled.Videocam, "onvif ip camera discovery nvr") { OnvifScreen(it) },
    Tool("rtsp", Category.SMART, R.string.t_rtsp, R.string.d_rtsp, Icons.Filled.LiveTv, "rtsp stream viewer camera player") { RtspScreen(it) },
    Tool("cast", Category.SMART, R.string.t_cast, R.string.d_cast, Icons.Filled.CastConnected, "chromecast dial google cast android tv youtube") { CastScreen(it) },

    Tool("audit", Category.SECURITY, R.string.t_audit, R.string.d_audit, Icons.Filled.GppMaybe, "risky open ports audit vulnerability") { AuditScreen(it) },
    Tool("arp", Category.SECURITY, R.string.t_arp, R.string.d_arp, Icons.Filled.Security, "arp spoofing mitm gateway duplicate mac") { ArpCheckScreen(it) },
    Tool("monitor", Category.SECURITY, R.string.t_monitor, R.string.d_monitor, Icons.Filled.NotificationsActive, "monitor new device alert inventory export") { SecurityScreen(standalone = true) },
    Tool("watcher", Category.SECURITY, R.string.t_watcher, R.string.d_watcher, Icons.Filled.Visibility, "watcher uptime monitor down up host site notify alert") { WatcherScreen(it) },
)

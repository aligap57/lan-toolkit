# LAN Toolkit (Android)

**[⬇ Download the latest release](https://github.com/aligap57/lan-toolkit/releases/latest)** · [فارسی](#fa)

All-in-one local-network toolkit for Android 8+ (Jetpack Compose, Material 3), AMOLED black theme with a glossy metallic look
and the blue accent of Music Tag Fixer 1.53 (`#1986E3` seed → `#34629B / #183150 / #102A49` button gradient, `#6BA4F5` accent).
English by default, Persian (فارسی, RTL) selectable in Settings.

## Tools
- **Discovery:** network scanner (ICMP/TCP sweep, ARP where allowed, NetBIOS, mDNS, SSDP, reverse DNS, OUI vendors), ping, mDNS/Bonjour (raw DNS-SD + Android NSD), SSDP/UPnP, NetBIOS & LLMNR, WS-Discovery, offline MAC vendor lookup
- **Scan & info:** TCP port scan with banners + UDP protocol probes, traceroute, DNS (all record types), whois, SNMP v1/v2c get/walk, network info + public IP
- **Wi-Fi & speed:** Wi-Fi analyzer with 2.4/5/6 GHz channel graph and least-crowded channels, LAN speed test (phone↔phone), internet speed test
- **Remote:** Wake-on-LAN, SSH, Telnet / raw TCP, VNC viewer, RDP hand-off, in-app browser for device web UIs
- **Files:** SMB, FTP/FTPS, SFTP, WebDAV browser; DLNA browse/play/cast; Wi-Fi Direct transfer; built-in HTTP and FTP server
- **Smart home:** MQTT, CoAP, ONVIF camera discovery + RTSP stream URIs, RTSP/HLS viewer, Chromecast/DIAL discovery and YouTube launch
- **Security:** inventory with background new-device alerts (WorkManager), risky open ports audit, ARP-spoofing / gateway fingerprint check, CSV/JSON export

## Build
```
./gradlew assembleRelease
```
The release signing key is read from `../lan-toolkit-keys/keystore.properties` (outside the repo, never committed);
without it the release build is signed with the debug key.

## License
GPL-3.0 — see [LICENSE](LICENSE).

---

<a id="fa"></a>
<div dir="rtl">

# LAN Toolkit

برنامه‌ی همه‌کاره‌ی اندروید برای ابزارهای شبکه محلی.

**[⬇ دانلود آخرین نسخه](https://github.com/aligap57/lan-toolkit/releases/latest)**

## امکانات
- اسکن شبکه و پیدا کردن دستگاه‌ها (mDNS، SSDP/UPnP، NetBIOS، WS-Discovery)
- فایل منیجر دوپنله برای حافظه گوشی و SMB/FTP/SFTP/WebDAV با نمایش پیشرفت انتقال
- پخش روی دستگاه دیگر با DLNA و مرورگر رسانه DLNA
- تست سرعت اینترنت و شبکه محلی
- پینگ، Latency، Traceroute، GeoPing و Watcher
- اسکن پورت، DNS، Whois، SNMP و ماشین‌حساب IP
- آنالیزور وای‌فای
- کنترل از راه دور با SSH، Telnet، VNC و RDP
- Wake-on-LAN
- اشتراک فایل با HTTP/FTP و انتقال با Wi-Fi Direct
- خانه هوشمند و دوربین‌ها (MQTT، CoAP، ONVIF، RTSP، Chromecast)
- بررسی امنیتی و هشدار دستگاه جدید
- موزیک پلیر با متن همگام آهنگ، نمایشگر عکس
- تم مشکی AMOLED و آبی فلزی، انگلیسی / فارسی

## لایسنس
GPL-3.0 — فایل [LICENSE](LICENSE) را ببینید.

</div>

import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:permission_handler/permission_handler.dart';
import 'package:share_plus/share_plus.dart';
import 'package:shared_preferences/shared_preferences.dart';

const _ch = MethodChannel('screenrec/native');

void main() => runApp(const App());

class App extends StatelessWidget {
  const App({super.key});

  ThemeData _theme(Brightness b) {
    final dark = b == Brightness.dark;
    final scheme = ColorScheme.fromSeed(
      seedColor: const Color(0xFFFF4D6D),
      brightness: b,
      primary: dark ? const Color(0xFFFF6B81) : const Color(0xFFE63B5A),
      tertiary: const Color(0xFF6C5CE7),
      surface: dark ? const Color(0xFF14161C) : const Color(0xFFFFFFFF),
    );
    return ThemeData(
      useMaterial3: true,
      brightness: b,
      colorScheme: scheme,
      scaffoldBackgroundColor:
          dark ? const Color(0xFF0B0D12) : const Color(0xFFF6F7FB),
      cardTheme: CardTheme(
        color: dark ? const Color(0xFF171A21) : Colors.white,
        elevation: 0,
        margin: EdgeInsets.zero,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(24),
          side: BorderSide(
            color: dark ? Colors.white.withOpacity(0.06) : const Color(0xFFEBEDF4),
          ),
        ),
      ),
      appBarTheme: AppBarTheme(
        backgroundColor: Colors.transparent,
        elevation: 0,
        centerTitle: true,
        foregroundColor: scheme.onSurface,
        titleTextStyle: TextStyle(
          fontSize: 19,
          fontWeight: FontWeight.w800,
          letterSpacing: 0.2,
          color: scheme.onSurface,
        ),
      ),
      tabBarTheme: TabBarTheme(
        indicatorSize: TabBarIndicatorSize.tab,
        dividerColor: Colors.transparent,
        indicator: BoxDecoration(
          borderRadius: BorderRadius.circular(14),
          gradient: const LinearGradient(
            colors: [Color(0xFFFF4D6D), Color(0xFFB23A8B)],
          ),
        ),
        labelColor: Colors.white,
        unselectedLabelColor: scheme.onSurfaceVariant,
        labelStyle: const TextStyle(fontWeight: FontWeight.bold),
      ),
      filledButtonTheme: FilledButtonThemeData(
        style: FilledButton.styleFrom(
          shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
          textStyle: const TextStyle(fontWeight: FontWeight.bold, fontSize: 15),
        ),
      ),
      outlinedButtonTheme: OutlinedButtonThemeData(
        style: OutlinedButton.styleFrom(
          shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(14)),
        ),
      ),
      snackBarTheme: SnackBarThemeData(
        behavior: SnackBarBehavior.floating,
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(14)),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      debugShowCheckedModeBanner: false,
      title: 'مسجل الشاشة',
      locale: const Locale('ar'),
      supportedLocales: const [Locale('ar')],
      localizationsDelegates: const [
        GlobalMaterialLocalizations.delegate,
        GlobalWidgetsLocalizations.delegate,
        GlobalCupertinoLocalizations.delegate,
      ],
      theme: _theme(Brightness.light),
      darkTheme: _theme(Brightness.dark),
      themeMode: ThemeMode.system,
      home: const Home(),
    );
  }
}

String _two(int n) => n.toString().padLeft(2, '0');

String _fmtTime(int s) =>
    '${_two(s ~/ 3600)}:${_two((s % 3600) ~/ 60)}:${_two(s % 60)}';

String _fmtSize(int b) {
  if (b < 1024 * 1024) return '${(b / 1024).toStringAsFixed(0)} ك.ب';
  if (b < 1024 * 1024 * 1024) return '${(b / 1048576).toStringAsFixed(1)} م.ب';
  return '${(b / 1073741824).toStringAsFixed(2)} ج.ب';
}

String _fmtDuration(int? seconds) {
  if (seconds == null) return '--:--';
  if (seconds <= 0) return '00:00';
  final h = seconds ~/ 3600;
  final m = (seconds % 3600) ~/ 60;
  final sec = seconds % 60;
  return h > 0 ? '${_two(h)}:${_two(m)}:${_two(sec)}' : '${_two(m)}:${_two(sec)}';
}

String _fmtDate(DateTime d) =>
    '${d.year}/${_two(d.month)}/${_two(d.day)}  ${_two(d.hour)}:${_two(d.minute)}';

bool _isAudio(String p) => p.endsWith('.m4a') || p.endsWith('.aac');

class Home extends StatefulWidget {
  const Home({super.key});

  @override
  State<Home> createState() => _HomeState();
}

class _HomeState extends State<Home>
    with WidgetsBindingObserver, SingleTickerProviderStateMixin {
  late final TabController tabs = TabController(length: 2, vsync: this);
  final GlobalKey<ScaffoldState> _scaffoldKey = GlobalKey<ScaffoldState>();

  bool rec = false, paused = false, muted = false, busy = false;
  bool finalizing = false, loading = true, overlayGranted = true, deviceAudioAvailable = false;
  bool permsRequested = false;
  String sortKey = 'date';
  bool sortDesc = true;
  Map<String, int> durations = {};
  bool mic = true, camera = false, countdown = true, deviceAudio = false;
  String mode = 'screen';
  int elapsed = 0, res = 1080, fps = 60, mbps = 16;
  int audioBitrate = 256000, sampleRate = 48000, channels = 2;
  String saveMode = 'app';
  String? folderName;
  bool restoring = true;
  String camShape = 'rect';
  int borderColor = 0xFFFFFFFF;
  String controlsPolicy = 'paused';
  String? current, lastErr, handledSaved;
  bool cameraPreview = false;
  List<File> files = [];
  Timer? timer;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _restoreSettings();
    WidgetsBinding.instance.addPostFrameCallback((_) => _firstRunPermissions());
    _poll();
    _loadFiles();
    _canOverlay();
    timer = Timer.periodic(const Duration(seconds: 1), (_) => _poll());
  }

  @override
  void dispose() {
    timer?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    tabs.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _canOverlay();
      _poll();
      _loadFiles();
    }
  }

  void _msg(String t) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(SnackBar(content: Text(t)));
  }

  /// يطلب كل الأذونات مرة واحدة عند أول تشغيل فقط، ثم لا يكرر الطلب.
  Future<void> _firstRunPermissions() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      if (prefs.getBool('perms_done') == true) {
        if (mounted) setState(() => permsRequested = true);
        await _canOverlay();
        return;
      }
      final statuses = await [
        Permission.microphone,
        Permission.camera,
        Permission.notification,
      ].request();
      final overlay = await _canOverlay();
      if (!overlay) await _ch.invokeMethod('overlaySettings');
      await prefs.setBool('perms_done', true);
      if (mounted) setState(() => permsRequested = true);
      final denied = statuses.entries.where((e) => !e.value.isGranted).length;
      if (denied > 0) {
        _msg('يمكنك منح الأذونات الناقصة من إعدادات النظام عند أول استخدام لكل ميزة');
      }
    } catch (_) {
      if (mounted) setState(() => permsRequested = true);
    }
  }

  /// لا يطلب الأذونات في كل تسجيل: يعتمد على الأذونات الممنوحة مسبقًا.
  Future<bool> _ensurePerm(Permission p) async {
    final st = await p.status;
    if (st.isGranted || st.isLimited) return true;
    if (st.isDenied) return (await p.request()).isGranted;
    return false;
  }

  Future<bool> _canOverlay() async {
    try {
      final ok = await _ch.invokeMethod<bool>('canOverlay') ?? false;
      if (mounted) setState(() => overlayGranted = ok);
      return ok;
    } catch (_) {
      return false;
    }
  }

  Future<void> _overlayHelp() async {
    await showDialog<void>(
      context: context,
      builder: (c) => AlertDialog(
        title: const Text('إذن الظهور فوق التطبيقات'),
        content: const Text(
            'لتظهر أداة التحكم العائمة والكاميرا فوق التطبيقات أثناء التسجيل، '
            'امنح إذن «الظهور فوق التطبيقات» ثم عُد للتطبيق.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(c), child: const Text('إلغاء')),
          FilledButton(
            onPressed: () async {
              Navigator.pop(c);
              await _ch.invokeMethod('overlaySettings');
            },
            child: const Text('فتح الإعدادات'),
          ),
        ],
      ),
    );
  }

  Future<void> _poll() async {
    try {
      final raw = await _ch.invokeMethod('status');
      if (raw is! Map || !mounted) return;
      final m = Map<String, dynamic>.from(raw);
      final now = m['recording'] == true;
      final was = rec;
      setState(() {
        rec = now;
        paused = m['paused'] == true;
        muted = m['muted'] == true;
        finalizing = m['finalizing'] == true;
        elapsed = ((m['elapsed'] as num? ?? 0) / 1000).floor();
        current = m['current'] as String?;
        overlayGranted = m['overlay'] == true;
        if (now) deviceAudio = m['deviceAudio'] == true;
        deviceAudioAvailable = m['deviceAudioAvailable'] == true;
        if (m['cameraShape'] is String) camShape = m['cameraShape'] as String;
        if (m['borderColor'] is int) borderColor = m['borderColor'] as int;
        if (m['folderName'] is String) folderName = m['folderName'] as String;
        if (m['controlsPolicy'] is String) controlsPolicy = m['controlsPolicy'] as String;
        if (now) {
          camera = m['camera'] == true;
          mode = (m['mode'] as String?) ?? mode;
        }
      });
      final err = m['error'] as String?;
      if (err != null && err != lastErr) {
        lastErr = err;
        _msg(err);
      }
      final saved = m['lastSaved'] as String?;
      if (!now && saved != null && saved != handledSaved) {
        handledSaved = saved;
        await _loadFiles();
        if (mounted) {
          _msg(saveMode == 'gallery'
              ? 'تم حفظ التسجيل ونسخه إلى المعرض'
              : 'تم حفظ التسجيل');
        }
      }
      if (was && !now) _loadFiles();
    } catch (_) {}
  }

  Future<void> _restoreSettings() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      if (!mounted) return;
      setState(() {
        mode = prefs.getString('mode') ?? mode;
        mic = prefs.getBool('mic') ?? mic;
        camera = prefs.getBool('camera') ?? camera;
        countdown = prefs.getBool('countdown') ?? countdown;
        deviceAudio = prefs.getBool('deviceAudio') ?? deviceAudio;
        res = prefs.getInt('res') ?? res;
        fps = prefs.getInt('fps') ?? fps;
        mbps = prefs.getInt('mbps') ?? mbps;
        audioBitrate = prefs.getInt('audioBitrate') ?? audioBitrate;
        sampleRate = prefs.getInt('sampleRate') ?? sampleRate;
        channels = prefs.getInt('channels') ?? channels;
        saveMode = prefs.getString('saveMode') ?? saveMode;
        controlsPolicy = prefs.getString('controlsPolicy') ?? controlsPolicy;
        camShape = prefs.getString('camShape') ?? camShape;
        borderColor = prefs.getInt('borderColor') ?? borderColor;
        sortKey = prefs.getString('sortKey') ?? sortKey;
        sortDesc = prefs.getBool('sortDesc') ?? sortDesc;
        folderName = prefs.getString('folderName');
        restoring = false;
      });
      if (prefs.getString('controlsPolicy') != null) {
        await _ch.invokeMethod('controlsPolicy', {'policy': prefs.getString('controlsPolicy')});
      }
      _loadFiles();
    } catch (_) {
      if (mounted) setState(() => restoring = false);
      _loadFiles();
    }
  }

  Future<void> _persist() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      await prefs.setString('mode', mode);
      await prefs.setBool('mic', mic);
      await prefs.setBool('camera', camera);
      await prefs.setBool('countdown', countdown);
      await prefs.setBool('deviceAudio', deviceAudio);
      await prefs.setInt('res', res);
      await prefs.setInt('fps', fps);
      await prefs.setInt('mbps', mbps);
      await prefs.setInt('audioBitrate', audioBitrate);
      await prefs.setInt('sampleRate', sampleRate);
      await prefs.setInt('channels', channels);
      await prefs.setString('saveMode', saveMode);
      await prefs.setString('controlsPolicy', controlsPolicy);
      await prefs.setString('camShape', camShape);
      await prefs.setInt('borderColor', borderColor);
      await prefs.setString('sortKey', sortKey);
      await prefs.setBool('sortDesc', sortDesc);
      if (folderName != null) await prefs.setString('folderName', folderName!);
    } catch (_) {}
  }

  Future<void> _pickFolder() async {
    try {
      final res = await _ch.invokeMethod('pickFolder');
      if (res == null) return;
      final map = Map<String, dynamic>.from(res as Map);
      final name = map['name'] as String?;
      if (mounted) setState(() => folderName = name);
      await _persist();
      _msg('سيتم حفظ التسجيلات في: ${name ?? "المجلد المختار"}');
    } on PlatformException catch (e) {
      _msg(e.message ?? 'تعذر اختيار المجلد');
    }
  }

  Future<void> _copyAllToFolder() async {
    if (folderName == null) {
      _msg('اختر مجلد الحفظ أولًا');
      return;
    }
    try {
      final count = await _ch.invokeMethod<int>('copyAllToFolder');
      _msg('تم نسخ ${count ?? 0} ملفًا إلى $folderName');
    } on PlatformException catch (e) {
      _msg(e.message ?? 'تعذر النسخ إلى المجلد');
    }
  }

  void _applySort(List<File> list) {
    int byDate(File a, File b) =>
        a.lastModifiedSync().compareTo(b.lastModifiedSync());
    int byName(File a, File b) {
      final x = a.path.split('/').last.toLowerCase();
      final y = b.path.split('/').last.toLowerCase();
      return x.compareTo(y);
    }
    final cmp = sortKey == 'name' ? byName : byDate;
    list.sort((a, b) => sortDesc ? cmp(b, a) : cmp(a, b));
  }

  Future<void> _loadDurations(List<File> list) async {
    for (final f in list) {
      if (durations.containsKey(f.path)) continue;
      try {
        final info = await _ch.invokeMethod('mediaInfo', {'path': f.path});
        if (info is Map) {
          final sec = (info['duration'] as num?)?.toInt();
          if (mounted && sec != null) {
            setState(() => durations[f.path] = sec);
          }
        }
      } catch (_) {
        if (mounted) setState(() => durations[f.path] = 0);
      }
    }
  }

  Future<void> _rename(File f) async {
    final name = f.path.split('/').last;
    final ext = name.contains('.') ? name.substring(name.lastIndexOf('.')) : '';
    final controller = TextEditingController(
      text: name.replaceFirst(RegExp(r'\.[^.]+$'), ''),
    );
    final ok = await showDialog<bool>(
      context: context,
      builder: (c) => AlertDialog(
        title: const Text('تغيير اسم الملف'),
        content: TextField(
          controller: controller,
          autofocus: true,
          decoration: InputDecoration(
            labelText: 'الاسم',
            suffixText: ext,
            helperText: 'لا تكتب الامتداد، يُضاف تلقائيًا',
          ),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('إلغاء')),
          FilledButton(onPressed: () => Navigator.pop(c, true), child: const Text('حفظ')),
        ],
      ),
    );
    if (ok != true) return;
    final raw = controller.text.trim();
    if (raw.isEmpty) {
      _msg('الاسم لا يمكن أن يكون فارغًا');
      return;
    }
    try {
      await _ch.invokeMethod('rename', {'path': f.path, 'name': raw});
      await _loadFiles();
      _msg('تم تغيير الاسم');
    } on PlatformException catch (e) {
      _msg(e.message ?? 'تعذر تغيير الاسم');
    } catch (_) {
      _msg('تعذر تغيير الاسم');
    }
  }

  Future<void> _loadFiles() async {
    try {
      final dirs = await _ch.invokeMethod('dirs');
      final dirMap = Map<String, dynamic>.from(dirs as Map);
      final list = <File>[];
      for (final key in ['video', 'audio']) {
        final d = Directory(dirMap[key] as String);
        if (!d.existsSync()) continue;
        list.addAll(d
            .listSync()
            .whereType<File>()
            .where((f) => f.path.endsWith('.mp4') || _isAudio(f.path)));
      }
      _applySort(list);
      if (!mounted) return;
      setState(() {
        files = list;
        loading = false;
      });
      _loadDurations(list);
    } catch (_) {
      if (mounted) setState(() => loading = false);
    }
  }

  Future<void> _toggleCameraPreview(bool show) async {
    if (!show) {
      await _ch.invokeMethod('cameraPreview', {'show': false});
      if (mounted) setState(() => cameraPreview = false);
      return;
    }
    if (!overlayGranted) {
      await _overlayHelp();
      if (!mounted) return;
      setState(() => camera = false);
      return;
    }
    final p = await Permission.camera.request();
    if (!p.isGranted) {
      if (mounted) setState(() => camera = false);
      _msg('لم يُمنح إذن الكاميرا');
      return;
    }
    final ok = await _ch.invokeMethod<bool>('cameraPreview', {'show': true}) ?? false;
    if (!ok) {
      _msg('تعذر عرض الكاميرا، تأكد من إذن الظهور فوق التطبيقات');
      if (mounted) setState(() => camera = false);
      return;
    }
    if (mounted) setState(() => cameraPreview = true);
    _msg('اسحب الكاميرا للتحريك، وقرّب بإصبعين للتكبير');
  }

  Future<void> _start() async {
    if (busy || rec) return;
    final overlay = await _canOverlay();
    if (!overlay) {
      await _overlayHelp();
      _msg('بعد منح الإذن اضغط «بدء التسجيل» مرة أخرى');
      return;
    }
    // كل مفتاح مستقل: المايك لا يتوقف على صوت الوسائط والعكس.
    var useMic = mode == 'audio' ? true : mic;
    var useDeviceAudio = mode == 'screen' && deviceAudio;
    if (useMic && !await _ensurePerm(Permission.microphone)) {
      useMic = false;
      if (mounted) setState(() => mic = false);
      _msg('إذن المايكروفون غير ممنوح، سيتم تسجيل الشاشة بلا مايك');
    }
    if (useDeviceAudio) {
      // صوت الوسائط لا يحتاج المايك، لكن النظام يطلب إذن التسجيل الصوتي كشرط تقني.
      final ok = await _ensurePerm(Permission.microphone);
      if (!ok) {
        useDeviceAudio = false;
        if (mounted) setState(() => deviceAudio = false);
        _msg('لتفعيل صوت الوسائط امنح إذن التسجيل الصوتي (وليس تشغيل المايك)');
      }
    }
    var useCam = camera && mode == 'screen';
    if (useCam && !await _ensurePerm(Permission.camera)) {
      useCam = false;
      if (mounted) setState(() => camera = false);
      _msg('لم يُمنح إذن الكاميرا، سيتم التسجيل بدونها');
    }

    if (countdown) {
      final go = await showDialog<bool>(
        context: context,
        barrierDismissible: false,
        builder: (_) => const CountdownDialog(),
      );
      if (go != true || !mounted) return;
    }
    setState(() => busy = true);
    try {
      if (cameraPreview) {
        await _ch.invokeMethod('cameraPreview', {'show': false});
        cameraPreview = false;
      }
      final started = await _ch
          .invokeMethod<bool>('start', {
            'mode': mode,
            'audio': useMic,
            'camera': useCam,
            'deviceAudio': useDeviceAudio,
            'height': res == 0 ? 1080 : res,
            'fps': fps,
            'bitrate': mbps * 1000000,
            'audioBitrate': audioBitrate,
            'sampleRate': sampleRate,
            'channels': channels,
            'autoGallery': saveMode == 'gallery',
            'folderSave': saveMode == 'folder' && folderName != null,
            'borderColor': borderColor,
          })
          .timeout(const Duration(seconds: 25));
      if (started == true) {
        await _poll();
        await Future.delayed(const Duration(milliseconds: 700));
        await _ch.invokeMethod('minimize');
      } else {
        _msg('تم رفض إذن تسجيل الشاشة');
      }
    } on TimeoutException {
      _msg('انتهت مهلة بدء التسجيل، حاول مرة أخرى');
    } on PlatformException catch (e) {
      _msg('تعذر بدء التسجيل: ${e.message}');
    } catch (_) {
      _msg('تعذر بدء التسجيل');
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> _stop() async {
    if (busy) return;
    setState(() => busy = true);
    try {
      await _ch.invokeMethod<String>('stop');
      await _loadFiles();
      _msg(saveMode == 'gallery'
          ? 'تم حفظ التسجيل ونسخه إلى المعرض'
          : 'تم حفظ التسجيل');
    } on PlatformException catch (e) {
      _msg('${e.message}');
    } finally {
      if (mounted) setState(() => busy = false);
      _poll();
    }
  }

  Future<void> _togglePause() async {
    await _ch.invokeMethod(paused ? 'resume' : 'pause');
    await _poll();
  }

  Future<void> _toggleDeviceAudio() => _toggleDeviceAudioValue(!deviceAudio);

  Future<void> _toggleDeviceAudioValue(bool next) async {
    try {
      await _ch.invokeMethod('deviceAudio', {'value': next});
      await _poll();
      if (next) {
        _msg('صوت الوسائط يعمل الآن — استمع لأي تطبيق وسيُدمج صوته مع المايك');
      } else {
        _msg('تم إيقاف التقاط صوت الوسائط');
      }
    } on PlatformException catch (e) {
      setState(() => deviceAudio = !next);
      _msg(e.message ?? 'تعذر تبديل صوت الوسائط');
    } catch (_) {
      setState(() => deviceAudio = !next);
      _msg('تعذر تبديل صوت الوسائط');
    }
  }

  Future<void> _toggleMute() async {
    await _ch.invokeMethod('mute', {'value': !muted});
    await _poll();
  }

  Future<void> _toggleRecordCamera() async {
    if (camera && !overlayGranted) {
      await _overlayHelp();
      return;
    }
    final p = await Permission.camera.request();
    if (!p.isGranted) {
      _msg('لم يُمنح إذن الكاميرا');
      return;
    }
    await _ch.invokeMethod('cameraToggle', {'value': !camera});
    await _poll();
  }

  Future<void> _openAnyFile() async {
    try {
      final picked = await _ch.invokeMethod('pickVideo');
      if (picked == null) return;
      final map = Map<String, dynamic>.from(picked as Map);
      final path = map['path'] as String?;
      if (path == null) return;
      await _ch.invokeMethod('player', {'path': path, 'title': map['name']});
      await _poll();
      await _loadFiles();
    } on PlatformException catch (e) {
      _msg(e.message ?? 'تعذر فتح الملف');
    } catch (_) {
      _msg('تعذر فتح الملف');
    }
  }

  Future<void> _openPlayer(File f) async {
    try {
      await _ch.invokeMethod('player', {'path': f.path});
    } on PlatformException catch (e) {
      _msg(e.message ?? 'تعذر فتح التسجيل');
    } catch (_) {
      _msg('تعذر فتح التسجيل');
    }
  }

  Future<void> _share(File f) async {
    try {
      await Share.shareXFiles(
          [XFile(f.path, mimeType: _isAudio(f.path) ? 'audio/mp4' : 'video/mp4')]);
    } catch (_) {
      _msg('تعذرت المشاركة');
    }
  }

  Future<void> _gallery(File f) async {
    try {
      await _ch.invokeMethod('gallery', {'path': f.path, 'audio': _isAudio(f.path)});
      _msg('تم الحفظ في المعرض');
    } on PlatformException catch (e) {
      _msg(e.message ?? 'تعذر الحفظ في المعرض');
    }
  }

  Future<void> _copyOne(File f) async {
    if (folderName == null) {
      await _pickFolder();
      if (folderName == null) return;
    }
    try {
      await _ch.invokeMethod('copyToFolder', {'path': f.path});
      _msg('تم النسخ إلى $folderName');
    } on PlatformException catch (e) {
      _msg(e.message ?? 'تعذر النسخ إلى المجلد');
    }
  }

  Future<void> _delete(File f) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (c) => AlertDialog(
        title: const Text('حذف التسجيل'),
        content: const Text('هل تريد حذف هذا الملف نهائيًا؟'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('إلغاء')),
          FilledButton(onPressed: () => Navigator.pop(c, true), child: const Text('حذف')),
        ],
      ),
    );
    if (ok != true) return;
    try {
      await f.delete();
      await _loadFiles();
      _msg('تم الحذف');
    } catch (_) {
      _msg('تعذر حذف الملف');
    }
  }

  // ---------------- UI helpers ----------------

  Widget _card({required Widget child, EdgeInsets? padding}) => Card(
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(22)),
        child: Padding(
          padding: padding ?? const EdgeInsets.all(16),
          child: child,
        ),
      );

  Widget _sectionTitle(String text, {IconData? icon}) => Padding(
        padding: const EdgeInsets.only(top: 4, bottom: 8),
        child: Row(
          children: [
            if (icon != null) ...[
              Icon(icon, size: 18, color: Theme.of(context).colorScheme.primary),
              const SizedBox(width: 8),
            ],
            Text(text, style: const TextStyle(fontSize: 16, fontWeight: FontWeight.bold)),
          ],
        ),
      );

  Widget _seg(String title, List<(int, String)> items, int value, ValueChanged<int> onChange) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Padding(
          padding: const EdgeInsets.only(top: 12, bottom: 6),
          child: Text(title,
              style: TextStyle(color: Theme.of(context).colorScheme.onSurfaceVariant)),
        ),
        SizedBox(
          width: double.infinity,
          child: SegmentedButton<int>(
            showSelectedIcon: false,
            segments: [for (final i in items) ButtonSegment(value: i.$1, label: Text(i.$2))],
            selected: {value},
            onSelectionChanged: rec
                ? null
                : (s) {
                    onChange(s.first);
                    _persist();
                  },
          ),
        ),
      ],
    );
  }

  Widget _switch(String title, String? sub, bool value, ValueChanged<bool>? onChanged) {
    return SwitchListTile(
      contentPadding: EdgeInsets.zero,
      title: Text(title),
      subtitle: sub == null ? null : Text(sub, style: const TextStyle(fontSize: 12)),
      value: value,
      onChanged: onChanged == null
          ? null
          : (v) {
              onChanged(v);
              _persist();
            },
    );
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Scaffold(
      key: _scaffoldKey,
      drawer: Drawer(child: SafeArea(child: _settingsBody(scheme))),
      drawerEnableOpenDragGesture: true,
      drawerEdgeDragWidth: 72,
      appBar: AppBar(
        title: const Text('مسجل الشاشة', style: TextStyle(fontWeight: FontWeight.bold)),
        centerTitle: false,
        leading: IconButton(
          icon: const Icon(Icons.menu_rounded),
          iconSize: 28,
          tooltip: 'الإعدادات',
          onPressed: () => _scaffoldKey.currentState?.openDrawer(),
        ),
        actions: const [],
        bottom: TabBar(
          controller: tabs,
          tabs: const [
            Tab(text: 'التسجيل'),
            Tab(text: 'التسجيلات'),
          ],
        ),
      ),
      body: SafeArea(
        child: GestureDetector(
          behavior: HitTestBehavior.translucent,
          onHorizontalDragEnd: (d) {
            // سحب لليمين يفتح قائمة الإعدادات (RTL: القائمة على اليمين).
            final v = d.primaryVelocity ?? 0;
            if (v > 250) _scaffoldKey.currentState?.openDrawer();
          },
          child: TabBarView(
            controller: tabs,
            children: [
              _recordTab(scheme),
              _libraryTab(scheme),
            ],
          ),
        ),
      ),
    );
  }

  Widget _settingsBody(ColorScheme scheme) {
    if (restoring) return const Center(child: CircularProgressIndicator());
    return ListView(
      padding: const EdgeInsets.fromLTRB(16, 14, 16, 32),
      children: [
        Row(
          children: [
            ClipRRect(
              borderRadius: BorderRadius.circular(12),
              child: Image.asset('assets/icon/app_icon.png', width: 40, height: 40, fit: BoxFit.cover),
            ),
            const SizedBox(width: 10),
            const Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text('إعدادات التسجيل', style: TextStyle(fontSize: 17, fontWeight: FontWeight.bold)),
                  Text('كل ما يخص الجودة والصوت والأداة والكاميرا', style: TextStyle(fontSize: 11.5)),
                ],
              ),
            ),
          ],
        ),
_card(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              _sectionTitle('نوع التسجيل', icon: Icons.tune),
              SizedBox(
                width: double.infinity,
                child: SegmentedButton<String>(
                  showSelectedIcon: false,
                  segments: const [
                    ButtonSegment(value: 'screen', icon: Icon(Icons.screen_share), label: Text('الشاشة')),
                    ButtonSegment(value: 'audio', icon: Icon(Icons.mic_none), label: Text('صوت فقط')),
                  ],
                  selected: {mode},
                  onSelectionChanged: rec
                      ? null
                      : (s) {
                          _persist();
                          setState(() {
                            mode = s.first;
                            if (mode == 'audio' && cameraPreview) {
                              _ch.invokeMethod('cameraPreview', {'show': false});
                              cameraPreview = false;
                              camera = false;
                            }
                          });
                        },
                ),
              ),
              _switch(
                  'تسجيل الصوت',
                  mode == 'audio'
                      ? 'إلزامي في وضع الصوت فقط (يمكن كتمه أثناء التسجيل)'
                      : 'المايكروفون (يمكن كتمه من الأداة أثناء التسجيل)',
                  mode == 'audio' ? true : mic,
                  rec || mode == 'audio' ? null : (v) => setState(() => mic = v)),
              if (mode == 'screen') ...[
                _seg('دقة الفيديو', const [(480, '480p'), (720, '720p'), (1080, '1080p')], res,
                    (v) => setState(() => res = v)),
                _seg('معدل الإطارات', const [(24, '24'), (30, '30'), (60, '60')], fps,
                    (v) => setState(() => fps = v)),
                _seg('جودة الفيديو', const [(4, 'منخفضة'), (8, 'متوسطة'), (16, 'عالية')], mbps,
                    (v) => setState(() => mbps = v)),
              ],
              if (mode == 'screen' && deviceAudio && rec && !deviceAudioAvailable)
                Padding(
                  padding: const EdgeInsets.only(bottom: 4),
                  child: Text(
                    'لم يتم تأكيد التقاط صوت الوسائط. تأكد من منح إذن الميكروفون، '
                    'وأن التطبيق الذي يشغّل الصوت لا يمنع التسجيل (DRM/بنوك).',
                    style: TextStyle(fontSize: 11.5, color: scheme.error),
                  ),
                ),
              if (mode == 'screen')
                _switch(
                    'صوت وسائط الجهاز',
                    'تسجيل الصوت الداخلي للتطبيقات ومزجه مع المايك (أندرويد 10+). '
                    'يمكن تشغيله أو إيقافه أثناء التسجيل من هنا أو من الأداة العائمة.',
                    deviceAudio,
                    (v) async {
                      setState(() => deviceAudio = v);
                      if (rec) {
                        await _toggleDeviceAudioValue(v);
                      }
                    }),
              _seg('جودة الصوت', const [(64000, '64k'), (128000, '128k'), (192000, '192k'), (256000, '256k')],
                  audioBitrate, (v) => setState(() => audioBitrate = v)),
              if (mode == 'audio') ...[
                _seg('معدل العينات', const [(44100, '44.1 kHz'), (48000, '48 kHz')], sampleRate,
                    (v) => setState(() => sampleRate = v)),
                _seg('القنوات', const [(1, 'أحادي'), (2, 'ستيريو')], channels,
                    (v) => setState(() => channels = v)),
              ],
            ],
          ),
        ),
        const SizedBox(height: 12),
        _card(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              _sectionTitle('مكان الحفظ', icon: Icons.folder_outlined),
              SizedBox(
                width: double.infinity,
                child: SegmentedButton<String>(
                  showSelectedIcon: false,
                  segments: const [
                    ButtonSegment(value: 'app', icon: Icon(Icons.phone_android), label: Text('التطبيق')),
                    ButtonSegment(value: 'gallery', icon: Icon(Icons.photo_library_outlined), label: Text('المعرض')),
                    ButtonSegment(value: 'folder', icon: Icon(Icons.folder_special_outlined), label: Text('مجلد')),
                  ],
                  selected: {saveMode},
                  onSelectionChanged: (s) {
                    setState(() => saveMode = s.first);
                    _persist();
                  },
                ),
              ),
              const SizedBox(height: 6),
              Text(
                saveMode == 'gallery'
                    ? 'يُحفظ الملف ويُنسخ تلقائيًا بعد الإيقاف إلى Movies/ScreenRecorder أو Music/ScreenRecorder (يتطلب أندرويد 10+).'
                    : saveMode == 'folder'
                        ? 'يُنسخ الملف تلقائيًا بعد كل تسجيل إلى المجلد الذي تختاره (مثل Download أو بطاقة SD).'
                        : 'تُحفظ الملفات داخل مجلد التطبيق، ويمكنك نسخها لأي مكان لاحقًا من قائمة التسجيلات.',
                style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
              ),
              const Divider(height: 24),
              _switch('عداد 5 ثوانٍ', 'يظهر على الشاشة قبل بدء التسجيل', countdown,
                  (v) => setState(() => countdown = v)),
            ],
          ),
        ),
        const SizedBox(height: 12),
        _card(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Expanded(child: _sectionTitle('الأداة العائمة', icon: Icons.open_in_new)),
                  IconButton(
                    onPressed: _showOverlayHelp,
                    icon: const Icon(Icons.help_outline, size: 20),
                    tooltip: 'كيف تعمل الأداة؟',
                  ),
                ],
              ),
              SizedBox(
                width: double.infinity,
                child: SegmentedButton<String>(
                  showSelectedIcon: false,
                  segments: const [
                    ButtonSegment(value: 'paused', icon: Icon(Icons.touch_app_outlined), label: Text('خفية تمامًا')),
                    ButtonSegment(value: 'always', icon: Icon(Icons.push_pin_outlined), label: Text('ظاهرة دائمًا')),
                  ],
                  selected: {controlsPolicy},
                  onSelectionChanged: (sel) async {
                    final policy = sel.first;
                    setState(() => controlsPolicy = policy);
                    await _persist();
                    await _ch.invokeMethod('controlsPolicy', {'policy': policy});
                    if (rec) {
                      await _ch.invokeMethod(policy == 'always' ? 'showTool' : 'hideTool');
                      await _poll();
                    }
                  },
                ),
              ),
              const SizedBox(height: 8),
              Text(
                controlsPolicy == 'paused'
                    ? 'أثناء التصوير لا تُرسم أي بكسل على الشاشة، فلا شيء في الفيديو. '
                      'المس الحافة اليمنى أو الشريط السفلي (مناطق لمس شفافة مع اهتزاز خفيف): '
                      'يتوقف التسجيل مؤقتًا وتظهر الأدوات بكامل أزرارها، واضغط «متابعة» فتختفي قبل استكمال التصوير.'
                      '\n'
                      'زر السهم لأسفل يصغّر الأداة إلى لسان صغير على حافة الشاشة — المسه لتكبيرها، '
                      'اسحبه لتحريكه رأسياً، واضغط عليه مطولًا لإخفائه نهائيًا.'
                    : 'تظهر الأداة فوق التطبيقات طوال التسجيل، وستظهر داخل الفيديو لأن أندرويد يسجّل كل ما يُرسم على الشاشة. '
                      'لا يوجد مربع أسود مع هذا الخيار.',
                style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
              ),
              TextButton.icon(
                onPressed: _showOverlayHelp,
                icon: const Icon(Icons.info_outline, size: 16),
                label: const Text('لماذا لا تظهر في الفيديو مع بقائها متاحة؟'),
              ),
              if (rec && controlsPolicy == 'paused') ...[
                const SizedBox(height: 10),
                FilledButton.tonalIcon(
                  onPressed: () async {
                    await _ch.invokeMethod('showTool');
                    await _poll();
                    _msg('اسحب لأسفل من أعلى الشاشة لفتح الإشعار والتحكم');
                  },
                  icon: const Icon(Icons.pause_circle_outline, size: 18),
                  label: const Text('إيقاف مؤقت وعرض الأداة'),
                ),
              ],
            ],
          ),
        ),
        if (mode == 'screen') ...[
          const SizedBox(height: 12),
          _card(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                _sectionTitle('الكاميرا العائمة', icon: Icons.videocam_outlined),
                _switch('تسجيل الكاميرا', 'نافذة صغيرة تظهر داخل الفيديو', camera,
                    rec ? null : (v) async {
                  setState(() => camera = v);
                  await _toggleCameraPreview(v);
                }),
                if (camera) ...[
                  Row(
                    children: [
                      Expanded(
                        child: OutlinedButton.icon(
                          onPressed: cameraPreview ? null : () => _toggleCameraPreview(true),
                          icon: const Icon(Icons.open_with, size: 18),
                          label: Text(cameraPreview ? 'المعاينة ظاهرة' : 'ضبط الحجم والمكان'),
                        ),
                      ),
                      const SizedBox(width: 8),
                      IconButton.filledTonal(
                        onPressed: () => _ch.invokeMethod('cameraFlip'),
                        icon: const Icon(Icons.flip_camera_android),
                        tooltip: 'تبديل الكاميرا',
                      ),
                    ],
                  ),
                  if (cameraPreview)
                    Align(
                      alignment: AlignmentDirectional.centerStart,
                      child: TextButton.icon(
                        onPressed: () => _toggleCameraPreview(false),
                        icon: const Icon(Icons.check, size: 18),
                        label: const Text('تم الضبط، إخفاء المعاينة'),
                      ),
                    ),
                  Text(
                    'اسحب نافذة الكاميرا لتحريكها، وقرّب بإصبعين لتكبيرها أو تصغيرها قبل التسجيل وأثناءه. '
                    'تبقى الكاميرا ظاهرة في الفيديو، بينما أزرار التحكم لا تظهر.',
                    style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
                  ),
                  const SizedBox(height: 8),
                  Text('شكل النافذة', style: TextStyle(color: scheme.onSurfaceVariant)),
                  const SizedBox(height: 6),
                  SizedBox(
                    width: double.infinity,
                    child: SegmentedButton<String>(
                      showSelectedIcon: false,
                      segments: const [
                        ButtonSegment(value: 'rect', icon: Icon(Icons.crop_portrait), label: Text('مستطيلة')),
                        ButtonSegment(value: 'square', icon: Icon(Icons.crop_square), label: Text('مربعة')),
                        ButtonSegment(value: 'circle', icon: Icon(Icons.circle_outlined), label: Text('دائرية')),
                      ],
                      selected: {camShape},
                      onSelectionChanged: (sel) async {
                        final shape = sel.first;
                        setState(() => camShape = shape);
                        await _persist();
                        await _ch.invokeMethod('cameraShape', {'shape': shape});
                      },
                    ),
                  ),
                  const SizedBox(height: 12),
                  Row(
                    children: [
                      Text('لون إطار الكاميرا', style: TextStyle(color: scheme.onSurfaceVariant)),
                      const Spacer(),
                      _borderPreview(borderColor),
                    ],
                  ),
                  const SizedBox(height: 8),
                  Wrap(
                    spacing: 10,
                    runSpacing: 10,
                    children: [
                      for (final c in _borderColors)
                        _colorDot(c.$1, c.$2),
                    ],
                  ),
                  const SizedBox(height: 6),
                  Text(
                    'اختر اللون قبل بدء التسجيل. الإطار يظهر حول نافذة الكاميرا فقط ولا يؤثر على التسجيل.',
                    style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
                  ),
                ],
              ],
            ),
          ),
          const SizedBox(height: 12),
        ],
        const SizedBox(height: 12),
        _card(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              _sectionTitle('توافق الأجهزة', icon: Icons.verified_user_outlined),
              Text(
                'سامسونج · هواوي · أوبو · أندرويد 10+',
                style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant),
              ),
              const SizedBox(height: 8),
              Text(
                'لضمان استمرار التسجيل في الخلفية، اسمح للتطبيق بالعمل دون توفير الطاقة. '
                'هذا يحمي التسجيل من الإيقاف التلقائي على واجهات الشركات المصنّعة.',
                style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
              ),
              const SizedBox(height: 8),
              OutlinedButton.icon(
                onPressed: () async {
                  try {
                    final exempt = await _ch.invokeMethod<bool>('batteryOptimization');
                    _msg(exempt == true
                        ? 'التطبيق مستثنى من توفير الطاقة ✓'
                        : 'إذا ظهرت شاشة النظام، اختر «السماح»');
                  } catch (_) {
                    _msg('افتح إعدادات البطارية واختر «غير مقيد» للتطبيق');
                  }
                },
                icon: const Icon(Icons.battery_saver, size: 18),
                label: const Text('إعفاء من توفير الطاقة'),
              ),
            ],
          ),
        ),
        const SizedBox(height: 12),
        _card(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              _sectionTitle('التواصل والدعم', icon: Icons.support_agent),
              const Text(
                'يسعدنا تواصلك للاستفسارات والاقتراحات ومشاكل التشغيل.',
                style: TextStyle(fontSize: 12),
              ),
              const SizedBox(height: 8),
              _contactTile(
                icon: Icons.alternate_email,
                color: const Color(0xFFE63B5A),
                title: 'البريد الإلكتروني',
                subtitle: 'hamadacapoo@gmail.com',
                onTap: () async {
                  final ok = await _ch.invokeMethod<bool>('openEmail');
                  if (ok != true) _msg('لا يوجد تطبيق بريد على الجهاز');
                },
              ),
              const Divider(height: 12),
              _contactTile(
                icon: Icons.chat,
                color: const Color(0xFF25D366),
                title: 'واتساب',
                subtitle: '01552525709',
                onTap: () async {
                  final ok = await _ch.invokeMethod<bool>('openWhatsApp');
                  if (ok != true) _msg('واتساب غير مثبّت — الرقم: 01552525709');
                },
              ),
              const Divider(height: 14),
              Row(
                children: [
                  Icon(Icons.code, size: 16, color: scheme.primary),
                  const SizedBox(width: 6),
                  const Expanded(
                    child: Text.rich(
                      TextSpan(
                        text: 'طُوِّر التطبيق بواسطة ',
                        children: [
                          TextSpan(
                            text: 'Hamada Capoo',
                            style: TextStyle(fontWeight: FontWeight.bold, color: Color(0xFFE63B5A)),
                          ),
                        ],
                      ),
                      style: TextStyle(fontSize: 12.5),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 6),
              Text('الإصدار 1.0',
                  style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant)),
            ],
          ),
        ),
        const SizedBox(height: 8),
        OutlinedButton.icon(
          onPressed: () => Navigator.of(context).maybePop(),
          style: OutlinedButton.styleFrom(minimumSize: const Size.fromHeight(46)),
          icon: const Icon(Icons.arrow_back),
          label: const Text('رجوع للتسجيل'),
        ),
      ],
    );
  }

  Widget _borderPreview(int color) => Container(
        width: 34,
        height: 34,
        decoration: BoxDecoration(
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: Color(color), width: 4),
          color: Colors.black.withOpacity(0.25),
        ),
      );

  Widget _colorDot(int color, String label) {
    final selected = borderColor == color;
    final isLight = color == 0xFFFFFFFF || color == 0xFFFFD400 || color == 0xFFB6FF00;
    return Tooltip(
      message: label,
      child: InkWell(
        borderRadius: BorderRadius.circular(30),
        onTap: () async {
          setState(() => borderColor = color);
          await _persist();
          await _ch.invokeMethod('borderColor', {'color': color});
        },
        child: AnimatedContainer(
          duration: const Duration(milliseconds: 150),
          width: 38,
          height: 38,
          decoration: BoxDecoration(
            color: Color(color),
            shape: BoxShape.circle,
            border: Border.all(
              color: selected
                  ? Theme.of(context).colorScheme.primary
                  : Theme.of(context).colorScheme.outlineVariant,
              width: selected ? 3.5 : 1,
            ),
            boxShadow: selected
                ? [BoxShadow(color: Color(color).withOpacity(0.5), blurRadius: 10, spreadRadius: 1)]
                : null,
          ),
          child: selected
              ? Icon(Icons.check, size: 20, color: isLight ? Colors.black87 : Colors.white)
              : null,
        ),
      ),
    );
  }

  Widget _contactTile({
    required IconData icon,
    required Color color,
    required String title,
    required String subtitle,
    required VoidCallback onTap,
  }) {
    return InkWell(
      borderRadius: BorderRadius.circular(14),
      onTap: onTap,
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 8),
        child: Row(
          children: [
            Container(
              width: 38,
              height: 38,
              decoration: BoxDecoration(
                color: color.withOpacity(0.14),
                borderRadius: BorderRadius.circular(12),
              ),
              child: Icon(icon, color: color, size: 20),
            ),
            const SizedBox(width: 10),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(title, style: const TextStyle(fontWeight: FontWeight.bold, fontSize: 13)),
                  Text(subtitle,
                      textDirection: TextDirection.ltr,
                      style: TextStyle(fontSize: 11.5, color: Theme.of(context).colorScheme.onSurfaceVariant)),
                ],
              ),
            ),
            Icon(Icons.open_in_new, size: 16, color: Theme.of(context).colorScheme.onSurfaceVariant),
          ],
        ),
      ),
    );
  }

  Widget _summaryChip(IconData icon, String text) => Container(
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
        decoration: BoxDecoration(
          color: Theme.of(context).colorScheme.surfaceContainerHighest.withOpacity(0.55),
          borderRadius: BorderRadius.circular(20),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, size: 14, color: Theme.of(context).colorScheme.primary),
            const SizedBox(width: 5),
            Text(text, style: const TextStyle(fontSize: 11.5)),
          ],
        ),
      );

  Widget _recordTab(ColorScheme scheme) {
    if (restoring) return const Center(child: CircularProgressIndicator());
    return ListView(
      padding: const EdgeInsets.fromLTRB(16, 12, 16, 28),
      children: [
        Container(
          decoration: BoxDecoration(
            borderRadius: BorderRadius.circular(26),
            gradient: LinearGradient(
              begin: AlignmentDirectional.topStart,
              end: AlignmentDirectional.bottomEnd,
              colors: rec
                  ? [const Color(0xFF3A0D1B), const Color(0xFF1A1020)]
                  : (Theme.of(context).brightness == Brightness.dark
                      ? [const Color(0xFF25123A), const Color(0xFF10131C)]
                      : [const Color(0xFFFFE8EE), const Color(0xFFEDE9FF)]),
            ),
            boxShadow: [
              BoxShadow(
                color: (rec ? Colors.redAccent : scheme.primary).withOpacity(0.18),
                blurRadius: 26,
                offset: const Offset(0, 12),
              ),
            ],
          ),
          child: Padding(
            padding: const EdgeInsets.symmetric(vertical: 22, horizontal: 16),
            child: Column(
              children: [
                Text(
                  _fmtTime(elapsed),
                  style: TextStyle(
                    fontSize: 46,
                    fontWeight: FontWeight.w300,
                    fontFeatures: const [FontFeature.tabularFigures()],
                    color: rec
                        ? (paused ? Colors.amber : scheme.primary)
                        : scheme.onSurfaceVariant,
                  ),
                ),
                const SizedBox(height: 2),
                Text(
                  finalizing
                      ? 'جارٍ تجهيز الملف...'
                      : rec
                          ? (paused ? 'التسجيل متوقف مؤقتًا' : 'جارٍ التسجيل...')
                          : (mode == 'audio' ? 'جاهز لتسجيل الصوت' : 'جاهز لتسجيل الشاشة'),
                  style: TextStyle(color: scheme.onSurfaceVariant),
                ),
                const SizedBox(height: 16),
                Wrap(
                  alignment: WrapAlignment.center,
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    _summaryChip(mode == 'audio' ? Icons.mic_none : Icons.screen_share,
                        mode == 'audio' ? 'صوت فقط' : 'الشاشة'),
                    if (mode == 'screen') _summaryChip(Icons.high_quality, '$res p'),
                    if (mode == 'screen') _summaryChip(Icons.speed, '$fps إطار'),
                    _summaryChip(
                        Icons.folder_outlined,
                        saveMode == 'gallery'
                            ? 'المعرض'
                            : saveMode == 'folder'
                                ? (folderName ?? 'اختر مجلدًا')
                                : 'ذاكرة التطبيق'),
                    _summaryChip(Icons.volume_up, '${(audioBitrate / 1000).round()} kbps'),
                    if (mode == 'screen')
                      _summaryChip(
                          deviceAudio ? Icons.music_note : Icons.music_off,
                          deviceAudio ? 'صوت الوسائط' : 'بلا صوت وسائط'),
                  ],
                ),
                const SizedBox(height: 18),
                Row(
                  mainAxisAlignment: MainAxisAlignment.center,
                  children: [
                    if (rec)
                      _roundAction(
                        icon: paused ? Icons.play_arrow : Icons.pause,
                        label: paused ? 'متابعة' : 'إيقاف مؤقت',
                        onTap: _togglePause,
                      ),
                    if (rec) const SizedBox(width: 16),
                    _recordButton(scheme),
                    if (rec) const SizedBox(width: 16),
                    if (rec)
                      _roundAction(
                        icon: camera ? Icons.videocam : Icons.videocam_off,
                        label: camera ? 'إخفاء الكاميرا' : 'إظهار الكاميرا',
                        onTap: mode == 'screen' ? _toggleRecordCamera : null,
                        active: camera,
                      ),
                  ],
                ),
                const SizedBox(height: 8),
                Text(
                  rec ? (paused ? 'اضغط الدائرة لإنهاء التسجيل' : 'اضغط الدائرة الكبيرة لإيقافه وحفظه') : 'اضغط الدائرة لبدء التسجيل',
                  textAlign: TextAlign.center,
                  style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
                ),
                if (rec) ...[
                  const SizedBox(height: 10),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    alignment: WrapAlignment.center,
                    children: [
                      OutlinedButton.icon(
                        onPressed: mic ? _toggleMute : null,
                        icon: Icon(muted ? Icons.mic_off : Icons.mic, size: 18),
                        label: Text(muted ? 'إلغاء كتم المايك' : 'كتم المايك'),
                      ),
                      if (mode == 'screen')
                        FilledButton.tonalIcon(
                          onPressed: busy ? null : _toggleDeviceAudio,
                          icon: Icon(deviceAudio ? Icons.music_note : Icons.music_off, size: 18),
                          label: Text(deviceAudio ? 'إيقاف صوت الوسائط' : 'تشغيل صوت الوسائط'),
                        ),
                    ],
                  ),
                  if (mode == 'screen' && deviceAudio)
                    Padding(
                      padding: const EdgeInsets.only(top: 6),
                      child: Text(
                        deviceAudioAvailable
                            ? 'صوت الوسائط يُسجَّل الآن بجانب صوت المايك ✓'
                            : 'جارٍ التحقق من صوت الوسائط…',
                        textAlign: TextAlign.center,
                        style: TextStyle(
                          fontSize: 11,
                          color: deviceAudioAvailable ? scheme.primary : scheme.onSurfaceVariant,
                        ),
                      ),
                    ),
                ],
              ],
            ),
          ),
        ),
        const SizedBox(height: 14),
        if (!overlayGranted)
          Container(
            decoration: BoxDecoration(
              color: scheme.errorContainer.withOpacity(0.35),
              borderRadius: BorderRadius.circular(16),
            ),
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
            child: Row(
              children: [
                Icon(Icons.warning_amber_rounded, size: 20, color: scheme.error),
                const SizedBox(width: 10),
                const Expanded(
                  child: Text(
                    'يلزم إذن الظهور فوق التطبيقات للأداة العائمة والكاميرا',
                    style: TextStyle(fontSize: 12.5),
                  ),
                ),
                TextButton(onPressed: _overlayHelp, child: const Text('منح')),
              ],
            ),
          ),
      ],
    );
  }

  Widget _roundAction({
    required IconData icon,
    required String label,
    VoidCallback? onTap,
    bool active = false,
  }) {
    final scheme = Theme.of(context).colorScheme;
    return Column(
      children: [
        IconButton.filledTonal(
          onPressed: onTap,
          iconSize: 24,
          tooltip: label,
          icon: Icon(icon, color: active ? scheme.primary : null),
        ),
        const SizedBox(height: 2),
        SizedBox(
          width: 64,
          child: Text(label,
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 9.5, color: scheme.onSurfaceVariant)),
        ),
      ],
    );
  }

  void _showOverlayHelp() {
    showDialog<void>(
      context: context,
      builder: (c) => AlertDialog(
        title: const Text('الأداة العائمة والفيديو'),
        content: const SingleChildScrollView(
          child: Text(
            'أندرويد يسجّل كل ما يُرسم على الشاشة، ولا يسمح لأي تطبيق بإخفاء نافذة ظاهرة من التسجيل '
            'إلا بجعلها «محمية»، والنتيجة تكون مربعًا أسود مكانها.\n\n'
            'لذلك يعمل الوضع الافتراضي «خفية تمامًا» هكذا: أثناء كتابة الفيديو لا يوجد أي شيء على الشاشة. '
            'لمس الحافة اليمنى أو الشريط السفلي (مناطق لمس شفافة مع اهتزاز) يوقف الكتابة مؤقتًا ويُظهر الأداة، '
            'و«متابعة» تخفيها قبل استئناف الكتابة. تحكّم أيضًا من إشعار النظام في أي لحظة دون إيقاف التصوير.\n\n'
            'وضع «ظاهرة دائمًا» يبقيها على الشاشة، وحينها ستظهر داخل الفيديو بشكلها الشفاف العادي وبلا أي مربع أسود.\n\n'
            'التطبيقات المحمية (بنوك، DRM) تظهر سوداء في أي تسجيل، وهذا قيد نظام لا يمكن تجاوزه.',
          ),
        ),
        actions: [
          FilledButton(onPressed: () => Navigator.pop(c), child: const Text('فهمت')),
        ],
      ),
    );
  }

  Widget _recordButton(ColorScheme scheme) {
    final preview = cameraPreview;
    return GestureDetector(
      onTap: (busy || finalizing) ? null : (rec ? _stop : _start),
      child: AnimatedContainer(
        duration: const Duration(milliseconds: 200),
        width: 86,
        height: 86,
        decoration: BoxDecoration(
          shape: BoxShape.circle,
          color: rec ? const Color(0xFFD32F2F) : scheme.primary,
          boxShadow: [
            BoxShadow(
                color: scheme.primary.withOpacity(preview ? 0.2 : 0.4),
                blurRadius: 22,
                spreadRadius: 2),
          ],
        ),
        child: busy
            ? const Padding(
                padding: EdgeInsets.all(28),
                child: CircularProgressIndicator(strokeWidth: 3, color: Colors.white))
            : Icon(rec ? Icons.stop_rounded : Icons.fiber_manual_record,
                size: 42, color: Colors.white),
      ),
    );
  }

  Widget _libraryTab(ColorScheme scheme) {
    if (loading) return const Center(child: CircularProgressIndicator());
    return RefreshIndicator(
      onRefresh: _loadFiles,
      child: files.isEmpty
              ? ListView(
                  padding: const EdgeInsets.all(32),
                  children: [
                    const SizedBox(height: 60),
                    Icon(Icons.video_library_outlined, size: 64, color: scheme.onSurfaceVariant),
                    const SizedBox(height: 16),
                    const Text('لا توجد تسجيلات بعد',
                        textAlign: TextAlign.center,
                        style: TextStyle(fontSize: 16, fontWeight: FontWeight.bold)),
                    const SizedBox(height: 6),
                    Text('سجّل الشاشة أو الصوت وستجد الملفات هنا',
                        textAlign: TextAlign.center,
                        style: TextStyle(color: scheme.onSurfaceVariant)),
                    const SizedBox(height: 18),
                    FilledButton.tonalIcon(
                      onPressed: _openAnyFile,
                      icon: const Icon(Icons.folder_open),
                      label: const Text('فتح أي ملف فيديو/صوت من الجهاز'),
                    ),
                    const SizedBox(height: 8),
                    Text(
                      'المشغّل المدمج يدعم MP4 وM4A وMKV وWebM وTS وFLV وغيرها، '
                      'ويستخدم فاكوك برمجي عند فشل العتاد، مع إصلاح تلقائي ثم خيار الفتح بتطبيق آخر.',
                      textAlign: TextAlign.center,
                      style: TextStyle(fontSize: 11.5, color: scheme.onSurfaceVariant),
                    ),
                  ],
                )
              : ListView.separated(
                  padding: const EdgeInsets.fromLTRB(16, 12, 16, 28),
                  itemCount: files.length + 1,
                  separatorBuilder: (_, __) => const SizedBox(height: 10),
                  itemBuilder: (context, i) {
                    if (i == 0) {
                      return Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Row(
                            children: [
                              Text('التسجيلات (${files.length})',
                                  style: const TextStyle(fontSize: 18, fontWeight: FontWeight.bold)),
                              const Spacer(),
                              IconButton(onPressed: _loadFiles, icon: const Icon(Icons.refresh, size: 20)),
                              IconButton(
                                onPressed: _openAnyFile,
                                icon: const Icon(Icons.folder_open, size: 20),
                                tooltip: 'فتح ملف فيديو/صوت من الجهاز',
                              ),
                            ],
                          ),
                          const SizedBox(height: 6),
                          Row(
                            children: [
                              Expanded(
                                child: OutlinedButton.icon(
                                  onPressed: _pickFolder,
                                  icon: const Icon(Icons.create_new_folder_outlined, size: 18),
                                  label: Text(
                                    folderName == null ? 'اختر مكان الحفظ' : 'الحفظ في: $folderName',
                                    maxLines: 1,
                                    overflow: TextOverflow.ellipsis,
                                  ),
                                ),
                              ),
                              if (folderName != null) ...[
                                const SizedBox(width: 6),
                                IconButton.filledTonal(
                                  onPressed: _copyAllToFolder,
                                  icon: const Icon(Icons.drive_file_move_outline, size: 18),
                                  tooltip: 'نسخ كل التسجيلات إلى المجلد',
                                ),
                              ],
                            ],
                          ),
                          const SizedBox(height: 6),
                          Wrap(
                            spacing: 6,
                            runSpacing: 6,
                            children: [
                              ChoiceChip(
                                label: const Text('بالاسم'),
                                selected: sortKey == 'name',
                                onSelected: (_) {
                                  setState(() {
                                    sortKey = 'name';
                                    _applySort(files);
                                  });
                                  _persist();
                                },
                              ),
                              ChoiceChip(
                                label: const Text('بالوقت'),
                                selected: sortKey == 'date',
                                onSelected: (_) {
                                  setState(() {
                                    sortKey = 'date';
                                    _applySort(files);
                                  });
                                  _persist();
                                },
                              ),
                              ChoiceChip(
                                avatar: Icon(sortDesc ? Icons.arrow_downward : Icons.arrow_upward, size: 16),
                                label: Text(sortDesc ? 'تنازلي' : 'تصاعدي'),
                                selected: true,
                                selectedColor: scheme.primaryContainer,
                                onSelected: (_) {
                                  setState(() {
                                    sortDesc = !sortDesc;
                                    _applySort(files);
                                  });
                                  _persist();
                                },
                              ),
                            ],
                          ),
                        ],
                      );
                    }
                    return _fileTile(files[i - 1], scheme);
                  },
                ),
    );
  }

  Widget _fileTile(File f, ColorScheme scheme) {
    final st = f.statSync();
    final audio = _isAudio(f.path);
    final name = f.path.split('/').last;
    return Card(
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
      child: ListTile(
        contentPadding: const EdgeInsets.symmetric(horizontal: 12, vertical: 4),
        onTap: () => _openPlayer(f),
        leading: CircleAvatar(
          radius: 23,
          backgroundColor: scheme.primary.withOpacity(0.15),
          child: Icon(audio ? Icons.graphic_eq : Icons.play_arrow_rounded, color: scheme.primary),
        ),
        title: Text(name, textDirection: TextDirection.ltr, textAlign: TextAlign.right, maxLines: 1),
        subtitle: Padding(
          padding: const EdgeInsets.only(top: 2),
          child: Text(
              '${_fmtSize(st.size)}  •  ${_fmtDuration(durations[f.path])}  •  ${_fmtDate(st.modified)}',
              style: const TextStyle(fontSize: 11.5)),
        ),
        trailing: PopupMenuButton<String>(
          onSelected: (v) async {
            if (v == 'share') await _share(f);
            if (v == 'gallery') await _gallery(f);
            if (v == 'delete') await _delete(f);
            if (v == 'open') await _openPlayer(f);
            if (v == 'rename') await _rename(f);
            if (v == 'folder') await _copyOne(f);
          },
          itemBuilder: (_) => const [
            PopupMenuItem(value: 'open', child: Text('تشغيل')),
            PopupMenuItem(value: 'rename', child: Text('تغيير الاسم')),
            PopupMenuItem(value: 'share', child: Text('مشاركة')),
            PopupMenuItem(value: 'folder', child: Text('نسخ إلى مجلد الحفظ')),
            PopupMenuItem(value: 'gallery', child: Text('حفظ في المعرض')),
            PopupMenuItem(value: 'delete', child: Text('حذف')),
          ],
        ),
      ),
    );
  }
}

const List<(int, String)> _borderColors = [
  (0xFFFFFFFF, 'أبيض'),
  (0xFFFF3B30, 'أحمر'),
  (0xFFFFD400, 'أصفر'),
  (0xFF35C759, 'أخضر'),
  (0xFF000000, 'أسود'),
  (0xFF8B1E3F, 'نبيتي'),
  (0xFF0A84FF, 'أزرق'),
  (0xFF32D6E6, 'سماوي'),
  (0xFFB6FF00, 'أخضر فسفوري'),
  (0xFFFF00C8, 'فوشيا'),
  (0xFFFF8FB1, 'بينك'),
];

class CountdownDialog extends StatefulWidget {
  const CountdownDialog({super.key});

  @override
  State<CountdownDialog> createState() => _CountdownDialogState();
}

class _CountdownDialogState extends State<CountdownDialog> {
  int n = 5;
  Timer? t;

  @override
  void initState() {
    super.initState();
    t = Timer.periodic(const Duration(seconds: 1), (timer) {
      if (n <= 1) {
        timer.cancel();
        if (mounted) Navigator.of(context).pop(true);
      } else {
        if (mounted) setState(() => n--);
      }
    });
  }

  @override
  void dispose() {
    t?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Dialog(
      backgroundColor: const Color(0xFF0B0D11),
      insetPadding: const EdgeInsets.all(24),
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(28)),
      child: Padding(
        padding: const EdgeInsets.all(26),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Text('استعد…', style: TextStyle(color: Colors.white70, fontSize: 16)),
            const SizedBox(height: 6),
            const Text('التسجيل يبدأ بعد',
                style: TextStyle(color: Colors.white38, fontSize: 12)),
            const SizedBox(height: 10),
            TweenAnimationBuilder<double>(
              key: ValueKey(n),
              tween: Tween(begin: 0.6, end: 1),
              duration: const Duration(milliseconds: 300),
              builder: (_, v, __) => Transform.scale(
                scale: v,
                child: Text('$n',
                    style: const TextStyle(
                        fontSize: 92,
                        fontWeight: FontWeight.w200,
                        color: Color(0xFFE53935))),
              ),
            ),
            const SizedBox(height: 6),
            const LinearProgressIndicator(minHeight: 4, color: Color(0xFFE53935)),
            const SizedBox(height: 18),
            TextButton(
              onPressed: () {
                t?.cancel();
                Navigator.of(context).pop(false);
              },
              child: const Text('إلغاء', style: TextStyle(color: Colors.white54)),
            ),
          ],
        ),
      ),
    );
  }
}

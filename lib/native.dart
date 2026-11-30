import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:latlong2/latlong.dart';

/// Verbindung zum nativen Android-Teil (Dienst, Daten, Töne, Berechtigungen).
class Native {
  static const _c = MethodChannel('pizza/native');

  static Future<Map<String, dynamic>> _json(String m, [dynamic a]) async {
    final s = await _c.invokeMethod<String>(m, a);
    return jsonDecode(s ?? '{}') as Map<String, dynamic>;
  }

  static Future<List<dynamic>> _list(String m, [dynamic a]) async {
    final s = await _c.invokeMethod<String>(m, a);
    return jsonDecode(s ?? '[]') as List<dynamic>;
  }

  static Future<Map<String, dynamic>> getSettings() => _json('getSettings');
  static Future<void> setSettings(Map<String, dynamic> s) => _c.invokeMethod('setSettings', jsonEncode(s));
  static Future<void> start() => _c.invokeMethod('start');
  static Future<void> stop() => _c.invokeMethod('stop');
  static Future<Map<String, dynamic>> status() => _json('status');
  static Future<Map<String, dynamic>> dataInfo() => _json('dataInfo');
  /// Startet den Download im Hintergrund: 'all', 'cameras' oder 'hotspots'.
  static Future<void> update(String what) => _c.invokeMethod('update', what);
  static Future<Map<String, dynamic>> updateProgress() => _json('updateProgress');
  static Future<void> cancelUpdate() => _c.invokeMethod('cancelUpdate');

  static Future<List<Poi>> query(double s, double w, double n, double e, Set<String> layers, {int max = 3000}) async {
    final l = await _list('query', {'s': s, 'w': w, 'n': n, 'e': e, 'layers': layers.toList(), 'max': max});
    return l.map((x) => Poi.fromJson(x as Map<String, dynamic>)).toList();
  }

  static Future<List<Poi>> reports() async =>
      (await _list('reports')).map((x) => Poi.fromJson(x as Map<String, dynamic>)).toList();
  static Future<void> deleteReport(String id) => _c.invokeMethod('deleteReport', id);
  static Future<void> addReport(LatLng p) => _c.invokeMethod('addReport', {'lat': p.latitude, 'lon': p.longitude});
  static Future<List<dynamic>> bondedDevices() => _list('bondedDevices');
  static Future<Map<String, dynamic>> tones() => _json('tones');
  static Future<void> testTone(String tone, int stage, [String? speech]) =>
      _c.invokeMethod('testTone', {'tone': tone, 'stage': stage, 'speech': speech});
  static Future<Map<String, dynamic>> perms() => _json('perms');
  static Future<void> requestPerm(String kind) => _c.invokeMethod('requestPerm', kind);

  /// App in den Hintergrund schicken – sichtbar bleibt nur das Overlay.
  static Future<void> minimize() => _c.invokeMethod('minimize');
  static Future<void> overlayShow() => _c.invokeMethod('overlayShow');
  static Future<void> overlayHide() => _c.invokeMethod('overlayHide');
}

class PoiType {
  static const fixed = 0;
  static const redlight = 1;
  static const section = 2;
  static const hotspot = 3;
  static const announced = 4;
  static const danger = 5;
  static const report = 6;

  static String name(int t) => switch (t) {
        fixed => 'Blitzer',
        redlight => 'Rotlichtblitzer',
        section => 'Abschnittskontrolle',
        hotspot => 'Bekannte Messstelle',
        announced => 'Angekündigte Kontrolle',
        danger => 'Gefahrenstelle',
        report => 'Eigene Meldung',
        _ => 'Hinweis',
      };
}

@immutable
class Poi {
  final String id;
  final LatLng pos;
  final int type;
  final int limit;
  final double dir; // -1 = unbekannt
  final String country, name, ref, town, last, until;
  final int count;

  const Poi({
    required this.id,
    required this.pos,
    required this.type,
    this.limit = 0,
    this.dir = -1,
    this.country = '',
    this.name = '',
    this.ref = '',
    this.town = '',
    this.last = '',
    this.until = '',
    this.count = 1,
  });

  factory Poi.fromJson(Map<String, dynamic> j) => Poi(
        id: j['id'] as String,
        pos: LatLng((j['lat'] as num).toDouble(), (j['lon'] as num).toDouble()),
        type: (j['type'] as num).toInt(),
        limit: (j['limit'] as num?)?.toInt() ?? 0,
        dir: (j['dir'] as num?)?.toDouble() ?? -1,
        country: j['country'] as String? ?? '',
        name: j['name'] as String? ?? '',
        ref: j['ref'] as String? ?? '',
        town: j['town'] as String? ?? '',
        last: j['last'] as String? ?? '',
        until: j['until'] as String? ?? '',
        count: (j['count'] as num?)?.toInt() ?? 1,
      );

  String get title => PoiType.name(type);

  String get subtitle {
    final p = <String>[];
    if (limit > 0) p.add('$limit km/h');
    if (name.isNotEmpty) p.add(name);
    if (ref.isNotEmpty) p.add(ref);
    if (town.isNotEmpty) p.add(town);
    if (type == PoiType.hotspot || type == PoiType.report) p.add('${count}× gemeldet');
    if (type == PoiType.danger) p.add('$count Unfälle (3 Jahre)');
    if (last.isNotEmpty) p.add('zuletzt $last');
    if (until.isNotEmpty) p.add('bis $until');
    if (dir >= 0) p.add('nur eine Richtung');
    return p.join(' · ');
  }
}

/// Einstellungen (gemeinsam mit dem nativen Dienst).
class AppState extends ChangeNotifier {
  static final AppState I = AppState._();
  AppState._();

  Map<String, dynamic> s = {};
  Map<String, String> tones = {};
  Timer? _save;

  Future<void> init() async {
    try {
      s = await Native.getSettings();
      tones = (await Native.tones()).map((k, v) => MapEntry(k, v as String));
    } catch (_) {}
  }

  T get<T>(String k, T def) {
    final v = s[k];
    if (v == null) return def;
    if (def is double && v is num) return v.toDouble() as T;
    if (def is int && v is num) return v.toInt() as T;
    if (v is T) return v;
    return def;
  }

  void set(String k, dynamic v) {
    s[k] = v;
    notifyListeners();
    _save?.cancel();
    _save = Timer(const Duration(milliseconds: 400), () => Native.setSettings(s));
  }

  bool country(String c) => (s['countries'] as Map?)?[c] == true;

  void setCountry(String c, bool v) {
    final m = Map<String, dynamic>.from((s['countries'] as Map?) ?? {});
    m[c] = v;
    set('countries', m);
  }

  List<String> get dataCountries => ((s['dataCountries'] as List?) ?? ['DE', 'AT']).cast<String>();
}

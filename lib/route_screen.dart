import 'dart:async';
import 'dart:convert';
import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter_map/flutter_map.dart';
import 'package:http/http.dart' as http;
import 'package:latlong2/latlong.dart';

import 'native.dart';
import 'widgets.dart';

const _ua = {'User-Agent': 'Pizza-Alarm/1.0 (github.com/Tang0Lima/Pizza-Alarm)'};

class Place {
  final String label;
  final LatLng? pos; // null = aktueller Standort
  const Place(this.label, this.pos);
  static const me = Place('Mein Standort', null);
}

class RouteHit {
  final Poi? poi;
  final String? trafficTitle;
  final LatLng pos;
  final double km; // ab Start
  RouteHit({this.poi, this.trafficTitle, required this.pos, required this.km});
}

class RouteScreen extends StatefulWidget {
  const RouteScreen({super.key});

  @override
  State<RouteScreen> createState() => RouteScreenState();
}

class RouteScreenState extends State<RouteScreen> {
  final _map = MapController();
  final List<Place?> _points = [Place.me, null];
  List<LatLng> _line = [];
  List<RouteHit> _hits = [];
  double _distKm = 0, _durMin = 0;
  bool _busy = false;
  String _error = '';
  bool _showDanger = false;

  Future<void> _pick(int i) async {
    final p = await Navigator.of(context).push<Place>(MaterialPageRoute(builder: (_) => const SearchPage()));
    if (p != null) setState(() => _points[i] = p);
  }

  Future<LatLng?> _myPos() async {
    final s = await Native.status();
    final lat = (s['lat'] as num?)?.toDouble();
    final lon = (s['lon'] as num?)?.toDouble();
    if (lat == null || lon == null) return null;
    return LatLng(lat, lon);
  }

  Future<void> _calc() async {
    if (_points.any((p) => p == null)) {
      setState(() => _error = 'Bitte Start, Ziel und alle Zwischenziele wählen');
      return;
    }
    setState(() {
      _busy = true;
      _error = '';
    });
    try {
      final coords = <LatLng>[];
      for (final p in _points) {
        final pos = p!.pos ?? await _myPos();
        if (pos == null) throw 'Eigene Position unbekannt – GPS einschalten oder Start manuell wählen';
        coords.add(pos);
      }
      final c = coords.map((p) => '${p.longitude},${p.latitude}').join(';');
      final r = await http.get(
        Uri.parse('https://router.project-osrm.org/route/v1/driving/$c?overview=full&geometries=geojson&steps=true'),
        headers: _ua,
      );
      if (r.statusCode != 200) throw 'Routing-Fehler (${r.statusCode})';
      final j = jsonDecode(r.body) as Map<String, dynamic>;
      final routes = j['routes'] as List?;
      if (routes == null || routes.isEmpty) throw 'Keine Route gefunden';
      final route = routes.first as Map<String, dynamic>;
      final line = [
        for (final p in (route['geometry']['coordinates'] as List))
          LatLng(((p as List)[1] as num).toDouble(), (p[0] as num).toDouble())
      ];
      final refs = <String>{};
      for (final leg in route['legs'] as List) {
        for (final st in (leg['steps'] as List? ?? [])) {
          final ref = (st as Map)['ref'] as String? ?? '';
          for (final m in RegExp(r'\bA\s?(\d{1,3})\b').allMatches(ref)) {
            refs.add('A${m.group(1)}');
          }
        }
      }
      _line = line;
      _distKm = (route['distance'] as num).toDouble() / 1000;
      _durMin = (route['duration'] as num).toDouble() / 60;
      _hits = await _analyse(line, refs);
      if (!mounted) return;
      setState(() {});
      _map.fitCamera(CameraFit.bounds(bounds: LatLngBounds.fromPoints(line), padding: const EdgeInsets.all(30)));
    } catch (e) {
      setState(() => _error = e.toString());
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  /// Sucht Blitzer/Messstellen/Meldungen entlang der Route.
  Future<List<RouteHit>> _analyse(List<LatLng> line, Set<String> autobahnen) async {
    final idx = _SegIndex(line);
    final b = LatLngBounds.fromPoints(line);
    final layers = {'cameras', 'reports', 'hotspots', if (_showDanger) 'dangers'};
    final pois = await Native.query(b.south - 0.01, b.west - 0.01, b.north + 0.01, b.east + 0.01, layers, max: 60000);
    final hits = <RouteHit>[];
    final today = DateTime.now().toIso8601String().substring(0, 10);
    for (final p in pois) {
      final tol = switch (p.type) { PoiType.hotspot || PoiType.announced => 120.0, PoiType.danger => 40.0, _ => 35.0 };
      final m = idx.nearest(p.pos, tol);
      if (m == null) continue;
      if (p.dir >= 0 && _angle(p.dir, m.bearing) > 50) continue;
      if (p.type == PoiType.announced && p.until.isNotEmpty && p.until.compareTo(today) < 0) continue;
      hits.add(RouteHit(poi: p, pos: p.pos, km: m.km));
    }
    // Autobahn-Meldungen (Stau/Sperrung)
    for (final a in autobahnen) {
      for (final svc in ['warning', 'closure']) {
        try {
          final r = await http.get(Uri.parse('https://verkehr.autobahn.de/o/autobahn/$a/services/$svc'), headers: _ua);
          if (r.statusCode != 200) continue;
          final l = (jsonDecode(r.body) as Map<String, dynamic>)[svc] as List? ?? [];
          for (final w in l) {
            final c = (w as Map)['coordinate'] as Map?;
            final lat = double.tryParse('${c?['lat']}');
            final lon = double.tryParse('${c?['long']}');
            if (lat == null || lon == null) continue;
            final pos = LatLng(lat, lon);
            final m = idx.nearest(pos, 250);
            if (m == null) continue;
            // Richtung prüfen, wenn Linie vorhanden
            final g = (w['geometry'] as Map?)?['coordinates'] as List?;
            if (g != null && g.length >= 2) {
              final a0 = g[0] as List, a1 = g[1] as List;
              final br = _bearing(LatLng((a0[1] as num).toDouble(), (a0[0] as num).toDouble()),
                  LatLng((a1[1] as num).toDouble(), (a1[0] as num).toDouble()));
              if (_angle(br, m.bearing) > 70) continue;
            }
            final kind = svc == 'closure'
                ? 'Sperrung'
                : ('${w['abnormalTrafficType']}'.contains('TRAFFIC') ? 'Stau' : 'Verkehrsmeldung');
            final sub = '${w['subtitle'] ?? ''}';
            hits.add(RouteHit(trafficTitle: '$kind: ${sub.isNotEmpty ? sub : w['title']}', pos: pos, km: m.km));
          }
        } catch (_) {}
      }
    }
    hits.sort((a, b) => a.km.compareTo(b.km));
    return hits;
  }

  @override
  Widget build(BuildContext context) {
    final t = Theme.of(context);
    final pad = MediaQuery.of(context).padding;
    final cams = _hits.where((h) => h.poi != null && h.poi!.type <= PoiType.section).length;
    return Column(
      children: [
        Padding(
          padding: EdgeInsets.fromLTRB(12, pad.top + 8, 12, 4),
          child: Column(children: [
            for (var i = 0; i < _points.length; i++)
              Padding(
                padding: const EdgeInsets.only(bottom: 4),
                child: Row(children: [
                  Icon(
                    i == 0 ? Icons.trip_origin : (i == _points.length - 1 ? Icons.place : Icons.more_vert),
                    color: i == _points.length - 1 ? Colors.red : null,
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: OutlinedButton(
                      style: OutlinedButton.styleFrom(alignment: Alignment.centerLeft),
                      onPressed: () => _pick(i),
                      child: Text(
                        _points[i]?.label ?? (i == 0 ? 'Start' : (i == _points.length - 1 ? 'Ziel wählen' : 'Zwischenziel')),
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                  ),
                  if (i > 0 && i < _points.length - 1)
                    IconButton(
                        icon: const Icon(Icons.close), onPressed: () => setState(() => _points.removeAt(i))),
                  if (i == 0)
                    IconButton(
                      tooltip: 'Start/Ziel tauschen',
                      icon: const Icon(Icons.swap_vert),
                      onPressed: () => setState(() {
                        final r = _points.reversed.toList();
                        _points
                          ..clear()
                          ..addAll(r);
                      }),
                    ),
                ]),
              ),
            Row(children: [
              TextButton.icon(
                onPressed: _points.length >= 7 ? null : () => setState(() => _points.insert(_points.length - 1, null)),
                icon: const Icon(Icons.add),
                label: const Text('Zwischenziel'),
              ),
              FilterChip(
                label: const Text('Gefahrenstellen'),
                selected: _showDanger,
                onSelected: (v) => setState(() => _showDanger = v),
              ),
              const Spacer(),
              FilledButton.icon(
                onPressed: _busy ? null : _calc,
                icon: _busy
                    ? const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2))
                    : const Icon(Icons.route),
                label: const Text('Route'),
              ),
            ]),
            if (_error.isNotEmpty) Text(_error, style: TextStyle(color: t.colorScheme.error)),
          ]),
        ),
        Expanded(
          flex: 5,
          child: FlutterMap(
            mapController: _map,
            options: MapOptions(
              initialCenter: const LatLng(50.5, 10.5),
              initialZoom: 5.5,
              interactionOptions: const InteractionOptions(flags: InteractiveFlag.all & ~InteractiveFlag.rotate),
            ),
            children: [
              TileLayer(
                urlTemplate: 'https://tile.openstreetmap.org/{z}/{x}/{y}.png',
                userAgentPackageName: 'de.tang0lima.pizza_alarm',
                tileBuilder: t.brightness == Brightness.dark ? darkModeTileBuilder : null,
              ),
              if (_line.isNotEmpty)
                PolylineLayer(polylines: [
                  Polyline(points: _line, strokeWidth: 5, color: const Color(0xFF1E88E5)),
                ]),
              MarkerLayer(markers: [
                for (final h in _hits)
                  Marker(
                    point: h.pos,
                    width: 26,
                    height: 26,
                    child: h.poi != null
                        ? PoiMarker(poi: h.poi!, onTap: () => showPoiSheet(context, h.poi!))
                        : const CircleAvatar(
                            backgroundColor: Color(0xFF6A1B9A),
                            child: Icon(Icons.traffic, size: 15, color: Colors.white),
                          ),
                  ),
                if (_line.isNotEmpty) ...[
                  Marker(point: _line.first, width: 20, height: 20, child: const Icon(Icons.trip_origin, color: Colors.green)),
                  Marker(point: _line.last, width: 30, height: 30, child: const Icon(Icons.place, color: Colors.red)),
                ],
              ]),
            ],
          ),
        ),
        if (_line.isNotEmpty)
          Container(
            width: double.infinity,
            color: t.colorScheme.surfaceContainerHigh,
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
            child: Text(
              '${_distKm.toStringAsFixed(0)} km · ${_durMin ~/ 60} h ${(_durMin % 60).round()} min · '
              '$cams Blitzer · ${_hits.length - cams} weitere Hinweise',
              style: t.textTheme.titleSmall,
            ),
          ),
        if (_line.isNotEmpty)
          Expanded(
            flex: 4,
            child: _hits.isEmpty
                ? const Center(child: Text('Keine Blitzer oder Meldungen entlang der Route'))
                : ListView.builder(
                    itemCount: _hits.length,
                    itemBuilder: (_, i) {
                      final h = _hits[i];
                      final p = h.poi;
                      return ListTile(
                        dense: true,
                        leading: p != null
                            ? CircleAvatar(
                                radius: 16,
                                backgroundColor: poiColor(p.type),
                                child: Icon(poiIcon(p.type), size: 16, color: Colors.white))
                            : const CircleAvatar(
                                radius: 16,
                                backgroundColor: Color(0xFF6A1B9A),
                                child: Icon(Icons.traffic, size: 16, color: Colors.white)),
                        title: Text(p?.title ?? h.trafficTitle ?? ''),
                        subtitle: p != null && p.subtitle.isNotEmpty ? Text(p.subtitle) : null,
                        trailing: Text('km ${h.km.toStringAsFixed(1).replaceAll('.', ',')}'),
                        onTap: () => _map.move(h.pos, 15),
                      );
                    },
                  ),
          ),
      ],
    );
  }
}

double _angle(double a, double b) {
  final d = (a - b).abs() % 360;
  return d > 180 ? 360 - d : d;
}

double _bearing(LatLng a, LatLng b) {
  final p1 = a.latitude * math.pi / 180, p2 = b.latitude * math.pi / 180;
  final dl = (b.longitude - a.longitude) * math.pi / 180;
  final y = math.sin(dl) * math.cos(p2);
  final x = math.cos(p1) * math.sin(p2) - math.sin(p1) * math.cos(p2) * math.cos(dl);
  return (math.atan2(y, x) * 180 / math.pi + 360) % 360;
}

class _SegMatch {
  final double km, bearing, dist;
  _SegMatch(this.km, this.bearing, this.dist);
}

/// Rasterindex über die Routensegmente für schnelle Abstandssuche.
class _SegIndex {
  final List<LatLng> line;
  final List<double> cum = [0];
  final Map<int, List<int>> cells = {};
  static const _c = 0.01;

  _SegIndex(this.line) {
    const d = Distance();
    for (var i = 1; i < line.length; i++) {
      cum.add(cum.last + d.as(LengthUnit.Meter, line[i - 1], line[i]));
    }
    for (var i = 0; i < line.length - 1; i++) {
      final a = line[i], b = line[i + 1];
      final la0 = (math.min(a.latitude, b.latitude) / _c).floor() - 1;
      final la1 = (math.max(a.latitude, b.latitude) / _c).floor() + 1;
      final lo0 = (math.min(a.longitude, b.longitude) / _c).floor() - 1;
      final lo1 = (math.max(a.longitude, b.longitude) / _c).floor() + 1;
      for (var x = la0; x <= la1; x++) {
        for (var y = lo0; y <= lo1; y++) {
          (cells[x * 100000 + y] ??= []).add(i);
        }
      }
    }
  }

  _SegMatch? nearest(LatLng p, double maxM) {
    final k = (p.latitude / _c).floor() * 100000 + (p.longitude / _c).floor();
    final segs = cells[k];
    if (segs == null) return null;
    _SegMatch? best;
    final cosLat = math.cos(p.latitude * math.pi / 180);
    for (final i in segs) {
      final a = line[i], b = line[i + 1];
      final ax = (a.longitude - p.longitude) * cosLat * 111320, ay = (a.latitude - p.latitude) * 110540;
      final bx = (b.longitude - p.longitude) * cosLat * 111320, by = (b.latitude - p.latitude) * 110540;
      final dx = bx - ax, dy = by - ay;
      final len2 = dx * dx + dy * dy;
      var t = len2 == 0 ? 0.0 : -(ax * dx + ay * dy) / len2;
      t = t.clamp(0.0, 1.0);
      final cx = ax + t * dx, cy = ay + t * dy;
      final dist = math.sqrt(cx * cx + cy * cy);
      if (dist > maxM) continue;
      if (best == null || dist < best.dist) {
        final km = (cum[i] + (cum[i + 1] - cum[i]) * t) / 1000;
        best = _SegMatch(km, _bearing(a, b), dist);
      }
    }
    return best;
  }
}

// ---------------- Ortssuche ----------------

class SearchPage extends StatefulWidget {
  const SearchPage({super.key});

  @override
  State<SearchPage> createState() => _SearchPageState();
}

class _SearchPageState extends State<SearchPage> {
  final _ctl = TextEditingController();
  Timer? _deb;
  List<Place> _res = [];
  bool _busy = false;
  LatLng? _bias;

  @override
  void initState() {
    super.initState();
    _loadBias();
  }

  Future<void> _loadBias() async {
    try {
      final s = await Native.status();
      final lat = (s['lat'] as num?)?.toDouble();
      final lon = (s['lon'] as num?)?.toDouble();
      if (lat != null && lon != null) _bias = LatLng(lat, lon);
    } catch (_) {}
  }

  @override
  void dispose() {
    _deb?.cancel();
    _ctl.dispose();
    super.dispose();
  }

  void _changed(String q) {
    _deb?.cancel();
    _deb = Timer(const Duration(milliseconds: 400), () => _search(q));
  }

  Future<void> _search(String q) async {
    if (q.trim().length < 3) return;
    setState(() => _busy = true);
    try {
      var url = 'https://photon.komoot.io/api/?q=${Uri.encodeQueryComponent(q)}&lang=de&limit=10';
      if (_bias != null) url += '&lat=${_bias!.latitude}&lon=${_bias!.longitude}';
      final r = await http.get(Uri.parse(url), headers: _ua);
      final j = jsonDecode(utf8.decode(r.bodyBytes)) as Map<String, dynamic>;
      final out = <Place>[];
      for (final f in j['features'] as List) {
        final pr = (f as Map)['properties'] as Map;
        final co = (f['geometry'] as Map)['coordinates'] as List;
        final parts = <String>[];
        final name = pr['name'] as String?;
        final street = pr['street'] as String?;
        final hn = pr['housenumber'] as String?;
        if (name != null) parts.add(name);
        if (street != null && street != name) parts.add(hn != null ? '$street $hn' : street);
        final city = [pr['postcode'], pr['city'] ?? pr['town'] ?? pr['village']].where((x) => x != null).join(' ');
        if (city.isNotEmpty && city != name) parts.add(city);
        final cc = pr['countrycode'] as String?;
        if (cc != null && cc != 'DE') parts.add(cc);
        out.add(Place(parts.join(', '), LatLng((co[1] as num).toDouble(), (co[0] as num).toDouble())));
      }
      if (mounted) setState(() => _res = out);
    } catch (_) {
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: TextField(
          controller: _ctl,
          autofocus: true,
          decoration: const InputDecoration(hintText: 'Ort, Adresse oder Ziel suchen', border: InputBorder.none),
          onChanged: _changed,
          onSubmitted: _search,
        ),
        bottom: _busy
            ? const PreferredSize(preferredSize: Size.fromHeight(3), child: LinearProgressIndicator())
            : null,
      ),
      body: SafeArea(
        top: false,
        child: ListView(
          children: [
            ListTile(
              leading: const Icon(Icons.my_location),
              title: const Text('Mein Standort'),
              onTap: () => Navigator.pop(context, Place.me),
            ),
            for (final p in _res)
              ListTile(
                leading: const Icon(Icons.place_outlined),
                title: Text(p.label),
                onTap: () => Navigator.pop(context, p),
              ),
          ],
        ),
      ),
    );
  }
}

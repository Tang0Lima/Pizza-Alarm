import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_map/flutter_map.dart';
import 'package:latlong2/latlong.dart';

import 'native.dart';
import 'widgets.dart';

class MapScreen extends StatefulWidget {
  final bool active;
  const MapScreen({super.key, required this.active});

  @override
  State<MapScreen> createState() => _MapScreenState();
}

class _MapScreenState extends State<MapScreen> {
  final _map = MapController();
  List<Poi> _pois = [];
  LatLng? _me;
  double _heading = -1;
  Timer? _debounce;
  Timer? _poll;
  bool _ready = false;
  bool _follow = false;
  final Set<String> _layers = {'cameras', 'reports', 'hotspots'};

  @override
  void initState() {
    super.initState();
    _poll = Timer.periodic(const Duration(seconds: 2), (_) {
      if (widget.active) _updateMe();
    });
  }

  @override
  void dispose() {
    _poll?.cancel();
    _debounce?.cancel();
    super.dispose();
  }

  @override
  void didUpdateWidget(covariant MapScreen oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.active && !oldWidget.active) {
      _updateMe(center: _me == null);
      _load();
    }
  }

  Future<void> _updateMe({bool center = false}) async {
    try {
      final s = await Native.status();
      final lat = (s['lat'] as num?)?.toDouble();
      final lon = (s['lon'] as num?)?.toDouble();
      if (lat == null || lon == null || !mounted) return;
      final p = LatLng(lat, lon);
      setState(() {
        _me = p;
        _heading = (s['heading'] as num?)?.toDouble() ?? -1;
      });
      if ((center || _follow) && _ready) _map.move(p, center ? 13 : _map.camera.zoom);
    } catch (_) {}
  }

  void _schedule() {
    _debounce?.cancel();
    _debounce = Timer(const Duration(milliseconds: 350), _load);
  }

  Future<void> _load() async {
    if (!_ready) return;
    final cam = _map.camera;
    if (cam.zoom < 9.5) {
      if (_pois.isNotEmpty) setState(() => _pois = []);
      return;
    }
    final b = cam.visibleBounds;
    try {
      final l = await Native.query(b.south, b.west, b.north, b.east, _layers, max: 1500);
      if (mounted) setState(() => _pois = l);
    } catch (_) {}
  }

  @override
  Widget build(BuildContext context) {
    final dark = Theme.of(context).brightness == Brightness.dark;
    final pad = MediaQuery.of(context).padding;
    return Stack(
      children: [
        FlutterMap(
          mapController: _map,
          options: MapOptions(
            initialCenter: const LatLng(50.5, 10.5),
            initialZoom: 6,
            minZoom: 4,
            maxZoom: 18,
            interactionOptions: const InteractionOptions(flags: InteractiveFlag.all & ~InteractiveFlag.rotate),
            onMapReady: () {
              _ready = true;
              _updateMe(center: true);
            },
            onPositionChanged: (camera, hasGesture) {
              if (hasGesture && _follow) setState(() => _follow = false);
              _schedule();
            },
            onLongPress: (_, p) => _askReport(p),
          ),
          children: [
            TileLayer(
              urlTemplate: 'https://tile.openstreetmap.org/{z}/{x}/{y}.png',
              userAgentPackageName: 'de.tang0lima.pizza_alarm',
              tileBuilder: dark ? darkModeTileBuilder : null,
            ),
            MarkerLayer(markers: [
              for (final p in _pois)
                Marker(
                  point: p.pos,
                  width: p.type == PoiType.danger ? 22 : 30,
                  height: p.type == PoiType.danger ? 22 : 30,
                  child: PoiMarker(
                    poi: p,
                    onTap: () => showPoiSheet(
                      context,
                      p,
                      onDelete: p.type == PoiType.report
                          ? () async {
                              await Native.deleteReport(p.id);
                              _load();
                            }
                          : null,
                    ),
                  ),
                ),
              if (_me != null) Marker(point: _me!, width: 26, height: 26, child: MeMarker(heading: _heading)),
            ]),
          ],
        ),
        // Ebenen
        Positioned(
          top: pad.top + 8,
          left: 8,
          right: 8,
          child: SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            child: Row(children: [
              _layer('cameras', 'Blitzer', Icons.photo_camera),
              _layer('hotspots', 'Messstellen', Icons.local_police),
              _layer('dangers', 'Gefahrenstellen', Icons.warning_amber),
              _layer('reports', 'Meine', Icons.flag),
            ]),
          ),
        ),
        Positioned(
          right: 12,
          bottom: 12,
          child: Column(children: [
            FloatingActionButton.small(
              heroTag: 'follow',
              onPressed: () {
                setState(() => _follow = true);
                _updateMe(center: true);
              },
              child: Icon(_follow ? Icons.my_location : Icons.location_searching),
            ),
          ]),
        ),
        Positioned(
          left: 8,
          bottom: 8,
          child: GestureDetector(
            onTap: () => openUrl('https://www.openstreetmap.org/copyright'),
            child: Container(
              padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
              color: Colors.white70,
              child: const Text('© OpenStreetMap', style: TextStyle(fontSize: 11, color: Colors.black87)),
            ),
          ),
        ),
        if (_ready && _map.camera.zoom < 9.5)
          Positioned(
            bottom: 70,
            left: 0,
            right: 0,
            child: Center(
              child: Card(
                child: Padding(
                  padding: EdgeInsets.symmetric(horizontal: 14, vertical: 8),
                  child: Text('Hineinzoomen, um Blitzer zu sehen'),
                ),
              ),
            ),
          ),
      ],
    );
  }

  Widget _layer(String key, String label, IconData icon) {
    final on = _layers.contains(key);
    return Padding(
      padding: const EdgeInsets.only(right: 6),
      child: FilterChip(
        avatar: Icon(icon, size: 18),
        label: Text(label),
        selected: on,
        onSelected: (v) {
          setState(() => v ? _layers.add(key) : _layers.remove(key));
          _load();
        },
      ),
    );
  }

  Future<void> _askReport(LatLng p) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('Messstelle eintragen?'),
        content: const Text('An dieser Stelle eine eigene Messstelle speichern. Du wirst dort künftig mit dem Hinweiston gewarnt.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('Abbrechen')),
          FilledButton(onPressed: () => Navigator.pop(ctx, true), child: const Text('Speichern')),
        ],
      ),
    );
    if (ok == true) {
      await Native.addReport(p);
      _load();
    }
  }
}

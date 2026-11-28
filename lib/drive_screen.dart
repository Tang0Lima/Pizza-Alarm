import 'dart:async';

import 'package:flutter/material.dart';
import 'package:latlong2/latlong.dart';

import 'native.dart';
import 'widgets.dart';

class DriveScreen extends StatefulWidget {
  final bool active;
  const DriveScreen({super.key, required this.active});

  @override
  State<DriveScreen> createState() => _DriveScreenState();
}

class _DriveScreenState extends State<DriveScreen> with WidgetsBindingObserver {
  Map<String, dynamic> _st = {};
  Map<String, dynamic> _perms = {};
  Map<String, dynamic> _info = {};
  Timer? _timer;
  bool _busyCam = false, _busyHot = false, _starting = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _refreshAll();
    _timer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (widget.active) _poll();
    });
  }

  @override
  void dispose() {
    _timer?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) _refreshAll();
  }

  @override
  void didUpdateWidget(covariant DriveScreen oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.active && !oldWidget.active) _refreshAll();
  }

  Future<void> _refreshAll() async {
    try {
      final p = await Native.perms();
      final i = await Native.dataInfo();
      if (!mounted) return;
      setState(() {
        _perms = p;
        _info = i;
      });
    } catch (_) {}
    _poll();
  }

  Future<void> _poll() async {
    try {
      final s = await Native.status();
      if (mounted) setState(() => _st = s);
    } catch (_) {}
  }

  bool get _running => _st['running'] == true;

  Future<void> _toggle() async {
    if (_running) {
      await Native.stop();
      await Future.delayed(const Duration(milliseconds: 300));
      _poll();
      return;
    }
    if (_perms['location'] != true) {
      await Native.requestPerm('location');
      return;
    }
    setState(() => _starting = true);
    try {
      await Native.start();
    } catch (e) {
      _snack('Start fehlgeschlagen: $e');
    }
    await Future.delayed(const Duration(milliseconds: 600));
    if (mounted) setState(() => _starting = false);
    _poll();
  }

  void _snack(String t) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(t)));
  }

  Future<void> _updateCams() async {
    setState(() => _busyCam = true);
    try {
      final n = await Native.updateCameras();
      _snack('$n Blitzer geladen');
    } catch (e) {
      _snack('Blitzer-Download fehlgeschlagen: $e');
    }
    if (mounted) setState(() => _busyCam = false);
    _refreshAll();
  }

  Future<void> _updateHot() async {
    setState(() => _busyHot = true);
    try {
      final err = await Native.updateHotspots();
      _snack(err.isEmpty ? 'Hotspots aktualisiert' : err);
    } catch (e) {
      _snack('Fehler: $e');
    }
    if (mounted) setState(() => _busyHot = false);
    _refreshAll();
  }

  Future<void> _report() async {
    final lat = (_st['lat'] as num?)?.toDouble();
    final lon = (_st['lon'] as num?)?.toDouble();
    if (lat == null || lon == null) {
      _snack('Keine Position bekannt');
      return;
    }
    await Native.addReport(LatLng(lat, lon));
    _snack('Messstelle an deiner Position gespeichert');
    _refreshAll();
  }

  @override
  Widget build(BuildContext context) {
    final t = Theme.of(context);
    final gps = _st['gps'] == true;
    final speed = (_st['speed'] as num?)?.toInt() ?? -1;
    final limit = (_st['limit'] as num?)?.toInt() ?? 0;
    final over = limit > 0 && limit != 7 && speed > limit;
    final road = [(_st['ref'] as String? ?? ''), (_st['road'] as String? ?? '')].where((x) => x.isNotEmpty).join(' · ');
    final country = _st['country'] as String? ?? '';
    final warnAllowed = _st['warnAllowed'] != false;
    final warnTitle = _st['warnTitle'] as String? ?? '';
    final warnDist = (_st['warnDist'] as num?)?.toInt() ?? -1;
    final missing = <String, String>{
      if (_perms['location'] != true) 'location': 'Standort (für GPS)',
      if (_perms['notifications'] != true) 'notifications': 'Benachrichtigungen (für den Hintergrunddienst)',
      if (_perms['overlay'] != true) 'overlay': 'Über anderen Apps anzeigen (schwebendes Fenster)',
      if (_perms['background'] != true) 'background': 'Standort „Immer erlauben“ (für Bluetooth-Autostart)',
      if (_perms['battery'] != true) 'battery': 'Akku-Optimierung aus (damit Android den Dienst nicht beendet)',
    };

    return SafeArea(
      bottom: false,
      child: ListView(
        padding: const EdgeInsets.fromLTRB(16, 12, 16, 24),
        children: [
          Row(children: [
            Text('Pizza-Alarm', style: t.textTheme.headlineSmall?.copyWith(fontWeight: FontWeight.bold)),
            const Spacer(),
            _Chip(
              icon: gps ? Icons.gps_fixed : Icons.gps_not_fixed,
              label: _running ? (gps ? 'GPS ok' : 'Suche GPS …') : 'Aus',
              color: _running ? (gps ? Colors.green : Colors.orange) : Colors.grey,
            ),
          ]),
          const SizedBox(height: 12),
          Card(
            child: Padding(
              padding: const EdgeInsets.all(20),
              child: Row(
                children: [
                  Expanded(
                    child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                      Text(
                        _running && speed >= 0 ? '$speed' : '–',
                        style: TextStyle(
                          fontSize: 72,
                          height: 1,
                          fontWeight: FontWeight.w800,
                          color: over ? Colors.red : null,
                        ),
                      ),
                      const Text('km/h'),
                      const SizedBox(height: 6),
                      Text(road.isEmpty ? (_running ? 'Straße wird ermittelt …' : '') : road,
                          maxLines: 2, overflow: TextOverflow.ellipsis, style: t.textTheme.bodySmall),
                    ]),
                  ),
                  LimitSign(limit: _running ? limit : 0, size: 84),
                ],
              ),
            ),
          ),
          if (_running && warnTitle.isNotEmpty)
            Card(
              color: Colors.deepOrange,
              child: ListTile(
                leading: const Icon(Icons.warning_amber, color: Colors.white),
                title: Text(warnTitle, style: const TextStyle(color: Colors.white, fontWeight: FontWeight.bold)),
                trailing: warnDist >= 0
                    ? Text(fmtDist(warnDist), style: const TextStyle(color: Colors.white, fontSize: 18))
                    : null,
              ),
            ),
          const SizedBox(height: 8),
          SizedBox(
            height: 64,
            child: FilledButton.icon(
              style: FilledButton.styleFrom(
                backgroundColor: _running ? Colors.red.shade700 : null,
                textStyle: const TextStyle(fontSize: 20, fontWeight: FontWeight.bold),
              ),
              onPressed: _starting ? null : _toggle,
              icon: Icon(_running ? Icons.stop : Icons.play_arrow, size: 30),
              label: Text(_running ? 'Fahrmodus beenden' : 'Fahrmodus starten'),
            ),
          ),
          const SizedBox(height: 8),
          if (_running)
            OutlinedButton.icon(
              onPressed: _report,
              icon: const Icon(Icons.flag),
              label: const Text('Messstelle hier melden'),
            ),
          if (_running)
            Padding(
              padding: const EdgeInsets.only(top: 4),
              child: Text(
                'Tipp: Im schwebenden Fenster lange drücken = Messstelle melden, antippen = App öffnen, ziehen = verschieben.',
                style: t.textTheme.bodySmall,
              ),
            ),
          const SizedBox(height: 12),
          if (_running)
            Card(
              color: warnAllowed ? null : t.colorScheme.surfaceContainerHighest,
              child: ListTile(
                leading: Icon(warnAllowed ? Icons.volume_up : Icons.volume_off),
                title: Text(warnAllowed
                    ? 'Blitzerwarnung aktiv${country.isNotEmpty ? ' ($country)' : ''}'
                    : 'Blitzerwarnung aus${country.isNotEmpty ? ' in $country' : ''}'),
                subtitle: Text(warnAllowed
                    ? 'Tempolimit, Stau und Blitzer werden angesagt.'
                    : 'Tempolimit und Stau laufen weiter. In Deutschland ist die Blitzerwarnung während der Fahrt '
                        'verboten (§ 23 Abs. 1c StVO). Länder lassen sich in den Einstellungen ändern.'),
              ),
            ),
          if (missing.isNotEmpty) ...[
            const SizedBox(height: 8),
            Text('Berechtigungen', style: t.textTheme.titleMedium),
            for (final e in missing.entries)
              Card(
                child: ListTile(
                  leading: const Icon(Icons.lock_open),
                  title: Text(e.value),
                  trailing: FilledButton.tonal(
                    onPressed: () async {
                      if (e.key == 'background' && _perms['location'] != true) {
                        _snack('Erst die normale Standortberechtigung erteilen');
                        return;
                      }
                      await Native.requestPerm(e.key);
                      await Future.delayed(const Duration(seconds: 1));
                      _refreshAll();
                    },
                    child: const Text('Erlauben'),
                  ),
                ),
              ),
          ],
          const SizedBox(height: 8),
          Text('Daten', style: t.textTheme.titleMedium),
          Card(
            child: Column(children: [
              ListTile(
                leading: const Icon(Icons.photo_camera),
                title: Text('${_info['cameras'] ?? 0} feste Blitzer'),
                subtitle: Text('OpenStreetMap (${_info['camerasCountries'] ?? ''}) · Stand '
                    '${fmtDate((_info['camerasUpdated'] as num?)?.toInt() ?? 0)}'),
                trailing: _busyCam
                    ? const SizedBox(width: 24, height: 24, child: CircularProgressIndicator(strokeWidth: 2))
                    : IconButton(icon: const Icon(Icons.refresh), onPressed: _updateCams),
              ),
              ListTile(
                leading: const Icon(Icons.local_police),
                title: Text('${_info['hotspots'] ?? 0} bekannte Messstellen · ${_info['dangers'] ?? 0} Gefahrenstellen'),
                subtitle: Text(
                  ((_info['hotspotsError'] as String?) ?? '').isNotEmpty
                      ? _info['hotspotsError'] as String
                      : 'Polizeimeldungen + Unfallatlas · Stand '
                          '${fmtDate((_info['hotspotsUpdated'] as num?)?.toInt() ?? 0)}',
                ),
                trailing: _busyHot
                    ? const SizedBox(width: 24, height: 24, child: CircularProgressIndicator(strokeWidth: 2))
                    : IconButton(icon: const Icon(Icons.refresh), onPressed: _updateHot),
              ),
              ListTile(
                leading: const Icon(Icons.flag),
                title: Text('${_info['reports'] ?? 0} eigene Meldungen'),
                subtitle: const Text('Auf der Karte antippen zum Löschen'),
              ),
            ]),
          ),
          if ((_info['cameras'] ?? 0) == 0)
            Padding(
              padding: const EdgeInsets.only(top: 8),
              child: FilledButton.tonalIcon(
                onPressed: _busyCam ? null : _updateCams,
                icon: const Icon(Icons.download),
                label: const Text('Blitzerdaten jetzt laden (dauert ca. 1 Minute)'),
              ),
            ),
        ],
      ),
    );
  }
}

class _Chip extends StatelessWidget {
  final IconData icon;
  final String label;
  final Color color;
  const _Chip({required this.icon, required this.label, required this.color});

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
      decoration: BoxDecoration(color: color.withAlpha(40), borderRadius: BorderRadius.circular(20)),
      child: Row(mainAxisSize: MainAxisSize.min, children: [
        Icon(icon, size: 16, color: color),
        const SizedBox(width: 6),
        Text(label, style: TextStyle(color: color, fontWeight: FontWeight.w600)),
      ]),
    );
  }
}

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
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
  Timer? _progTimer;
  Map<String, dynamic> _prog = {};
  bool _starting = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _refreshAll();
    _timer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (widget.active) _poll();
    });
    _progTimer = Timer.periodic(const Duration(milliseconds: 500), (_) {
      if (widget.active) _pollProgress();
    });
  }

  @override
  void dispose() {
    _timer?.cancel();
    _progTimer?.cancel();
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
    var ok = false;
    try {
      await Native.start();
      ok = true;
    } catch (e) {
      _snack('Start fehlgeschlagen: $e');
    }
    final a = AppState.I;
    if (ok && a.get<bool>('startMinimized', true) && a.get<bool>('overlay', true) && _perms['overlay'] == true) {
      await Future.delayed(const Duration(milliseconds: 700));
      await Native.minimize();
    }
    await Future.delayed(const Duration(milliseconds: 600));
    if (mounted) setState(() => _starting = false);
    _poll();
  }

  void _snack(String t) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(t)));
  }

  bool get _updating => _prog['running'] == true;

  Future<void> _pollProgress() async {
    try {
      final p = await Native.updateProgress();
      if (!mounted) return;
      final wasRunning = _updating;
      setState(() => _prog = p);
      if (wasRunning && p['running'] != true && p['done'] == true) {
        final err = p['error'] as String? ?? '';
        _snack(err.isEmpty ? 'Fertig: ${p['text']}' : 'Fehler: $err');
        _refreshAll();
      }
    } catch (_) {}
  }

  Future<void> _update(String what) async {
    if (_updating) return;
    try {
      await Native.update(what);
      setState(() => _prog = {'running': true, 'text': 'Startet …', 'fraction': 0.0});
    } catch (e) {
      _snack('Download konnte nicht starten: $e');
    }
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

  String _elapsed() {
    final start = (_prog['start'] as num?)?.toInt();
    final sec = start != null && _updating
        ? (DateTime.now().millisecondsSinceEpoch - start) ~/ 1000
        : ((_prog['elapsed'] as num?)?.toInt() ?? 0);
    return '${sec ~/ 60}:${(sec % 60).toString().padLeft(2, '0')}';
  }

  Widget _progressCard(ThemeData t) {
    final frac = ((_prog['fraction'] as num?)?.toDouble() ?? 0).clamp(0.0, 1.0);
    return Card(
      child: Padding(
        padding: const EdgeInsets.fromLTRB(14, 14, 8, 10),
        child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          Row(children: [
            Expanded(
              child: Text(
                'Lade Datenbank${_prog['steps'] != null ? ' (${_prog['step']}/${_prog['steps']})' : ''}',
                style: const TextStyle(fontWeight: FontWeight.bold),
              ),
            ),
            Text('${(frac * 100).round()} % · ${_elapsed()}'),
            IconButton(
              tooltip: 'Abbrechen',
              icon: const Icon(Icons.close),
              onPressed: () => Native.cancelUpdate(),
            ),
          ]),
          ClipRRect(
            borderRadius: BorderRadius.circular(4),
            child: LinearProgressIndicator(minHeight: 8, value: frac),
          ),
          if (_prog['stepIndeterminate'] == true) ...[
            const SizedBox(height: 4),
            const LinearProgressIndicator(minHeight: 2),
          ],
          const SizedBox(height: 6),
          Text(_prog['text'] as String? ?? '', style: t.textTheme.bodySmall),
          Text('Läuft auch weiter, wenn du die App schließt.', style: t.textTheme.bodySmall),
        ]),
      ),
    );
  }

  Widget _logCard(ThemeData t, {List<String>? lines, String? title}) {
    final ls = lines ?? ((_prog['log'] as List?) ?? const []).cast<String>();
    final done = !_updating;
    return Card(
      clipBehavior: Clip.antiAlias,
      child: ExpansionTile(
        leading: const Icon(Icons.terminal),
        title: Text(title ?? (done ? 'Protokoll des letzten Downloads' : 'Download-Protokoll')),
        subtitle: Text(ls.isEmpty ? '' : ls.last, maxLines: 1, overflow: TextOverflow.ellipsis),
        children: [
          Container(
            height: 260,
            width: double.infinity,
            color: Colors.black,
            child: ListView.builder(
              reverse: true,
              padding: const EdgeInsets.all(8),
              itemCount: ls.length,
              itemBuilder: (_, i) => SelectableText(
                ls[ls.length - 1 - i],
                style: const TextStyle(fontFamily: 'monospace', fontSize: 11, color: Color(0xFFB9F6CA)),
              ),
            ),
          ),
          TextButton.icon(
            onPressed: () {
              Clipboard.setData(ClipboardData(text: ls.join('\n')));
              _snack('Protokoll kopiert');
            },
            icon: const Icon(Icons.copy),
            label: const Text('Kopieren'),
          ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final t = Theme.of(context);
    final gps = _st['gps'] == true;
    final acc = (_st['acc'] as num?)?.round() ?? -1;
    final roadText = _st['roadText'] as String? ?? '';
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
              label: !_running ? 'Aus' : (gps ? 'GPS ±${acc < 0 ? '?' : acc} m' : 'Suche GPS …'),
              color: !_running
                  ? Colors.grey
                  : (!gps ? Colors.red : (acc >= 0 && acc <= 10 ? Colors.green : (acc <= 25 ? Colors.orange : Colors.deepOrange))),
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
                      Text(road.isEmpty ? (_running ? (gps ? 'Straße wird ermittelt …' : 'Warte auf GPS …') : '') : road,
                          maxLines: 2, overflow: TextOverflow.ellipsis, style: t.textTheme.bodyMedium),
                      if (_running && gps)
                        Padding(
                          padding: const EdgeInsets.only(top: 4),
                          child: Text(
                            [
                              if (roadText.isNotEmpty && _st['roadState'] != 'ok') roadText,
                              if ((_st['matchInfo'] as String? ?? '').isNotEmpty) 'OSM: ${_st['matchInfo']}',
                            ].join('\n'),
                            style: t.textTheme.bodySmall?.copyWith(
                                color: _st['roadState'] == 'error' ? Colors.red : t.colorScheme.outline),
                          ),
                        ),
                    ]),
                  ),
                  Column(children: [
                    LimitSign(limit: _running ? limit : 0, size: 84, estimated: _st['limitEst'] == true),
                    if (_running && _st['limitEst'] == true)
                      Text('geschätzt', style: t.textTheme.bodySmall),
                  ]),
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
          if (_running && _perms['overlay'] == true)
            Padding(
              padding: const EdgeInsets.only(bottom: 6),
              child: Row(children: [
                Expanded(
                  child: OutlinedButton.icon(
                    onPressed: () async {
                      if (_st['overlayHidden'] == true) {
                        await Native.overlayShow();
                      } else {
                        await Native.overlayHide();
                      }
                      await Future.delayed(const Duration(milliseconds: 300));
                      _poll();
                    },
                    icon: Icon(_st['overlayHidden'] == true ? Icons.visibility : Icons.visibility_off),
                    label: Text(_st['overlayHidden'] == true ? 'Overlay zeigen' : 'Overlay schließen'),
                  ),
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: FilledButton.tonalIcon(
                    onPressed: () => Native.minimize(),
                    icon: const Icon(Icons.picture_in_picture_alt),
                    label: const Text('Nur Overlay'),
                  ),
                ),
              ]),
            ),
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
          Row(children: [
            Text('Daten', style: t.textTheme.titleMedium),
            const Spacer(),
            TextButton.icon(
              onPressed: _updating ? null : () => _update('all'),
              icon: const Icon(Icons.download),
              label: const Text('Alles aktualisieren'),
            ),
          ]),
          if (_updating) _progressCard(t),
          if (((_prog['log'] as List?) ?? const []).isNotEmpty) _logCard(t),
          if (_running && ((_st['roadLog'] as List?) ?? const []).isNotEmpty)
            _logCard(t, lines: ((_st['roadLog'] as List?) ?? const []).cast<String>(), title: 'Straßendaten-Protokoll'),
          Card(
            child: Column(children: [
              ListTile(
                leading: const Icon(Icons.photo_camera),
                title: Text('${_info['cameras'] ?? 0} feste Blitzer'),
                isThreeLine: true,
                subtitle: Text('OpenStreetMap (${_info['camerasCountries'] ?? ''}) · Stand '
                    '${fmtDate((_info['camerasUpdated'] as num?)?.toInt() ?? 0)}\n'
                    '${nextAuto((_info['camerasUpdated'] as num?)?.toInt() ?? 0, 14, empty: (_info['cameras'] ?? 0) == 0)}'),
                trailing: IconButton(
                    icon: const Icon(Icons.refresh), onPressed: _updating ? null : () => _update('cameras')),
              ),
              ListTile(
                leading: const Icon(Icons.local_police),
                title: Text('${_info['hotspots'] ?? 0} bekannte Messstellen · ${_info['dangers'] ?? 0} Gefahrenstellen'),
                isThreeLine: true,
                subtitle: Text(
                  (((_info['hotspotsError'] as String?) ?? '').isNotEmpty
                          ? _info['hotspotsError'] as String
                          : 'Polizeimeldungen + Unfallatlas · Stand '
                              '${fmtDate((_info['hotspotsUpdated'] as num?)?.toInt() ?? 0)}') +
                      '\n${nextAuto((_info['hotspotsUpdated'] as num?)?.toInt() ?? 0, 3)}',
                ),
                trailing: IconButton(
                    icon: const Icon(Icons.refresh), onPressed: _updating ? null : () => _update('hotspots')),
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
                onPressed: _updating ? null : () => _update('all'),
                icon: const Icon(Icons.download),
                label: const Text('Datenbank jetzt laden (dauert ca. 1–2 Minuten)'),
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

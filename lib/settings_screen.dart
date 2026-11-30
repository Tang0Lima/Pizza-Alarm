import 'package:flutter/material.dart';

import 'native.dart';
import 'widgets.dart';

class SettingsScreen extends StatefulWidget {
  const SettingsScreen({super.key});

  @override
  State<SettingsScreen> createState() => _SettingsScreenState();
}

class _SettingsScreenState extends State<SettingsScreen> {
  final a = AppState.I;
  List<dynamic> _devices = [];
  Map<String, dynamic> _perms = {};

  @override
  void initState() {
    super.initState();
    a.addListener(_changed);
    _loadPerms().then((_) => _loadDevices());
  }

  @override
  void dispose() {
    a.removeListener(_changed);
    super.dispose();
  }

  void _changed() => setState(() {});

  Future<void> _loadPerms() async {
    try {
      final p = await Native.perms();
      if (mounted) setState(() => _perms = p);
    } catch (_) {}
  }

  Future<void> _loadDevices({bool ask = false}) async {
    if (_perms['bluetooth'] != true) {
      if (!ask) return;
      await Native.requestPerm('bluetooth');
      // warten, bis der Nutzer den Dialog beantwortet hat
      for (var i = 0; i < 30 && _perms['bluetooth'] != true; i++) {
        await Future.delayed(const Duration(milliseconds: 500));
        await _loadPerms();
      }
      if (_perms['bluetooth'] != true) return;
    }
    try {
      final d = await Native.bondedDevices();
      int rank(dynamic x) => (x['connected'] == true ? 0 : 2) + (x['kind'] == 'audio' ? 0 : 1);
      d.sort((x, y) {
        final r = rank(x).compareTo(rank(y));
        return r != 0 ? r : '${x['name']}'.toLowerCase().compareTo('${y['name']}'.toLowerCase());
      });
      if (mounted) setState(() => _devices = d);
    } catch (_) {}
  }

  IconData _btIcon(String kind) => switch (kind) {
        'audio' => Icons.directions_car,
        'phone' => Icons.smartphone,
        'computer' => Icons.laptop,
        'wearable' => Icons.watch,
        _ => Icons.bluetooth,
      };

  // ---------- Bausteine ----------

  Widget _header(String t) => Padding(
        padding: const EdgeInsets.fromLTRB(16, 20, 16, 4),
        child: Text(t,
            style: TextStyle(color: Theme.of(context).colorScheme.primary, fontWeight: FontWeight.bold)),
      );

  Widget _switch(String k, String title, [String? sub]) => SwitchListTile(
        title: Text(title),
        subtitle: sub != null ? Text(sub) : null,
        value: a.get<bool>(k, false),
        onChanged: (v) => a.set(k, v),
      );

  Widget _slider(String k, String title, double min, double max, int div, String Function(double) fmt) {
    final v = a.get<double>(k, min).clamp(min, max);
    return ListTile(
      title: Text('$title: ${fmt(v)}'),
      subtitle: Slider(
        value: v,
        min: min,
        max: max,
        divisions: div,
        label: fmt(v),
        onChanged: (x) => a.set(k, x),
      ),
    );
  }

  Widget _tone(String k, String title, int stage) {
    final cur = a.get<String>(k, 'doppelpiep');
    return ListTile(
      title: Text(title),
      subtitle: DropdownButton<String>(
        isExpanded: true,
        value: a.tones.containsKey(cur) ? cur : (a.tones.isNotEmpty ? a.tones.keys.first : null),
        items: [
          for (final e in a.tones.entries) DropdownMenuItem(value: e.key, child: Text(e.value)),
        ],
        onChanged: (v) {
          if (v == null) return;
          a.set(k, v);
          Native.testTone(v, stage);
        },
      ),
      trailing: IconButton(
        icon: const Icon(Icons.play_circle_outline),
        onPressed: () => Native.testTone(cur, stage),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final t = Theme.of(context);
    final mode = a.get<String>('warnMode', 'time');
    final stages = a.get<int>('stages', 3);
    final btName = a.get<String>('btName', '');
    final dataC = a.dataCountries;

    return SafeArea(
      bottom: false,
      child: ListView(
        padding: const EdgeInsets.only(bottom: 24),
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 12, 16, 0),
            child: Text('Einstellungen', style: t.textTheme.headlineSmall?.copyWith(fontWeight: FontWeight.bold)),
          ),

          // ----------------------------------------------------------------
          _header('Blitzerwarnung nach Land'),
          const Padding(
            padding: EdgeInsets.symmetric(horizontal: 16),
            child: Text(
              'In Deutschland ist eine Blitzerwarnung während der Fahrt verboten (§ 23 Abs. 1c StVO, 75 € + 1 Punkt – '
              'auch über das Handy von Mitfahrern). In Österreich sind Apps mit Standort-Datenbank erlaubt. '
              'Tempolimit, Stau und Routenvorschau funktionieren überall. Rechtslage ohne Gewähr – du entscheidest.',
              style: TextStyle(fontSize: 12),
            ),
          ),
          for (final c in const [
            ['DE', 'Deutschland'],
            ['AT', 'Österreich'],
            ['CH', 'Schweiz'],
            ['IT', 'Italien'],
            ['OTHER', 'Andere Länder'],
          ])
            SwitchListTile(
              dense: true,
              title: Text('Blitzer ansagen in ${c[1]}'),
              value: a.country(c[0]),
              onChanged: (v) => a.setCountry(c[0], v),
            ),

          // ----------------------------------------------------------------
          _header('Wovor warnen?'),
          _switch('warnFixed', 'Feste Blitzer'),
          _switch('warnRedlight', 'Rotlichtblitzer'),
          _switch('warnSection', 'Abschnittskontrollen'),
          _switch('warnHotspot', 'Bekannte Messstellen', 'Aus Polizeimeldungen – Hinweis beim Befahren der Straße'),
          _switch('warnAnnounced', 'Angekündigte Kontrollen', 'Von der Polizei vorab veröffentlicht'),
          _switch('warnReports', 'Eigene Meldungen'),
          _switch('warnDanger', 'Gefahrenstellen', 'Unfallhäufungen (Unfallatlas) – dort wird oft kontrolliert'),
          _switch('warnTraffic', 'Stau & Sperrungen', 'Autobahn GmbH (Deutschland), optional TomTom'),

          // ----------------------------------------------------------------
          _header('Wann und wie oft?'),
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 16),
            child: SegmentedButton<String>(
              segments: const [
                ButtonSegment(value: 'time', label: Text('Nach Zeit'), icon: Icon(Icons.timer_outlined)),
                ButtonSegment(value: 'distance', label: Text('Nach Strecke'), icon: Icon(Icons.straighten)),
              ],
              selected: {mode},
              onSelectionChanged: (v) => a.set('warnMode', v.first),
            ),
          ),
          if (mode == 'time') ...[
            _slider('warnSeconds', 'Vorwarnzeit', 10, 60, 10, (v) => '${v.round()} s vorher'),
            _slider('warnMinDistance', 'Mindestens', 100, 800, 14, (v) => '${v.round()} m'),
            _slider('warnMaxDistance', 'Höchstens', 500, 3000, 10, (v) => '${v.round()} m'),
          ] else
            _slider('warnDistance', 'Vorwarnung', 200, 2000, 18, (v) => '${v.round()} m vorher'),
          ListTile(
            title: const Text('Anzahl Warnungen pro Blitzer'),
            subtitle: Padding(
              padding: const EdgeInsets.only(top: 6),
              child: SegmentedButton<int>(
                segments: const [
                  ButtonSegment(value: 1, label: Text('1×')),
                  ButtonSegment(value: 2, label: Text('2×')),
                  ButtonSegment(value: 3, label: Text('3×')),
                ],
                selected: {stages},
                onSelectionChanged: (v) => a.set('stages', v.first),
              ),
            ),
          ),
          _switch('escalate', 'Energischer beim Näherkommen', 'Höher, schneller und öfter je näher der Blitzer'),
          ListTile(
            title: const Text('Wiederholen bis vorbei'),
            trailing: DropdownButton<int>(
              value: const [0, 10, 20, 30].contains(a.get<int>('repeatEverySec', 0)) ? a.get<int>('repeatEverySec', 0) : 0,
              items: const [
                DropdownMenuItem(value: 0, child: Text('Aus')),
                DropdownMenuItem(value: 10, child: Text('alle 10 s')),
                DropdownMenuItem(value: 20, child: Text('alle 20 s')),
                DropdownMenuItem(value: 30, child: Text('alle 30 s')),
              ],
              onChanged: (v) => a.set('repeatEverySec', v ?? 0),
            ),
          ),
          _switch('onlyIfTooFast', 'Nur warnen, wenn zu schnell', 'Ton nur, wenn du über dem Limit am Blitzer fährst'),
          if (a.get<bool>('onlyIfTooFast', false))
            _slider('tolerance', 'Toleranz', 0, 15, 15, (v) => '+${v.round()} km/h'),
          _switch('directionFilter', 'Nur in Messrichtung warnen',
              'Wenn die Richtung in OSM eingetragen ist. Sonst wird in beide Richtungen gewarnt.'),

          // ----------------------------------------------------------------
          _header('Töne'),
          _tone('tone', 'Warnton Blitzer', 1),
          if (stages > 1 && a.get<bool>('escalate', true))
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16),
              child: Wrap(spacing: 8, children: [
                for (final s in [1, 2, 3])
                  ActionChip(
                    label: Text('Stufe $s anhören'),
                    onPressed: () => Native.testTone(a.get<String>('tone', 'doppelpiep'), s),
                  ),
              ]),
            ),
          _tone('toneHint', 'Hinweiston (Messstellen, Meldungen)', 1),
          _tone('toneTraffic', 'Verkehrston (Stau)', 1),
          _slider('volume', 'Lautstärke', 0.1, 1.0, 9, (v) => '${(v * 100).round()} %'),
          ListTile(
            title: const Text('Ausgabe'),
            subtitle: Padding(
              padding: const EdgeInsets.only(top: 6),
              child: SegmentedButton<String>(
                segments: const [
                  ButtonSegment(value: 'auto', label: Text('Bluetooth/Auto'), icon: Icon(Icons.bluetooth_audio)),
                  ButtonSegment(value: 'phone', label: Text('Handy'), icon: Icon(Icons.smartphone)),
                ],
                selected: {a.get<String>('output', 'auto')},
                onSelectionChanged: (v) => a.set('output', v.first),
              ),
            ),
          ),
          _switch('tts', 'Sprachansage', 'z. B. „Blitzer in 400 Metern, Tempo 70“'),
          if (a.get<bool>('tts', false))
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16),
              child: OutlinedButton.icon(
                onPressed: () => Native.testTone(a.get<String>('tone', 'doppelpiep'), 1, 'Blitzer in 400 Metern, Tempo 70'),
                icon: const Icon(Icons.record_voice_over),
                label: const Text('Ansage testen'),
              ),
            ),
          _switch('vibrate', 'Zusätzlich vibrieren'),
          _switch('gpsSound', 'Ton bei GPS-Verlust', 'Gong, wenn das GPS-Signal weg ist, Dreiklang, wenn es wieder da ist'),

          // ----------------------------------------------------------------
          _header('Tempo'),
          _switch('showLimit', 'Erlaubte Geschwindigkeit anzeigen', 'Aus OpenStreetMap (Abdeckung meist gut, ohne Gewähr)'),
          _switch('overspeedWarn', 'Bei Überschreitung warnen'),
          if (a.get<bool>('overspeedWarn', true))
            _slider('overspeedTolerance', 'Toleranz', 0, 20, 20, (v) => '+${v.round()} km/h'),

          // ----------------------------------------------------------------
          _header('Verkehr'),
          _slider('trafficDistanceKm', 'Stau-Vorwarnung', 1, 10, 9, (v) => '${v.round()} km'),
          ListTile(
            title: const Text('TomTom-API-Schlüssel (optional)'),
            subtitle: const Text(
                'Für Stau/Unfälle auch auf Land- und Bundesstraßen sowie in Österreich. Kostenlos unter '
                'developer.tomtom.com (2.500 Abfragen pro Tag).'),
            trailing: const Icon(Icons.edit),
            onTap: () => _editText('tomtomKey', 'TomTom-API-Schlüssel'),
          ),

          // ----------------------------------------------------------------
          _header('Schwebendes Fenster'),
          _switch('overlay', 'Overlay anzeigen', 'Tempo, Limit und Warnungen über allen Apps'),
          _switch('startMinimized', 'Beim Start in den Overlay-Modus',
              'Nach „Fahrmodus starten“ geht die App in den Hintergrund, nur das Overlay bleibt sichtbar'),
          _slider('overlayScale', 'Größe', 0.7, 1.6, 9, (v) => '${(v * 100).round()} %'),
          if (_perms['overlay'] != true)
            ListTile(
              leading: const Icon(Icons.lock_open, color: Colors.orange),
              title: const Text('Berechtigung „Über anderen Apps anzeigen“ fehlt'),
              trailing: FilledButton.tonal(
                onPressed: () async {
                  await Native.requestPerm('overlay');
                },
                child: const Text('Erlauben'),
              ),
            ),

          // ----------------------------------------------------------------
          _header('Automatisch starten (Bluetooth)'),
          _switch('btAutostart', 'Starten, wenn das Auto verbunden ist'),
          ListTile(
            leading: const Icon(Icons.bluetooth_connected),
            title: Text(btName.isEmpty ? 'Noch kein Gerät gewählt' : 'Gewählt: $btName'),
            subtitle: const Text('Gekoppelte Geräte aus den Android-Einstellungen'),
            trailing: IconButton(
              tooltip: 'Liste aktualisieren',
              icon: const Icon(Icons.refresh),
              onPressed: () => _loadDevices(ask: true),
            ),
          ),
          if (_perms['bluetooth'] != true)
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16),
              child: FilledButton.tonalIcon(
                onPressed: () => _loadDevices(ask: true),
                icon: const Icon(Icons.lock_open),
                label: const Text('Bluetooth-Berechtigung erteilen und Geräte anzeigen'),
              ),
            )
          else
            ExpansionTile(
              leading: const Icon(Icons.devices_other),
              title: Text('Gespeicherte Geräte (${_devices.length})'),
              subtitle: const Text('Aufklappen, um ein Gerät zu wählen'),
              onExpansionChanged: (open) {
                if (open) _loadDevices();
              },
              children: [
                if (_devices.isEmpty)
                  const ListTile(dense: true, title: Text('Keine gekoppelten Geräte gefunden. Ist Bluetooth an?'))
                else
                  for (final d in _devices)
                    ListTile(
                      dense: true,
                      leading: Icon(_btIcon('${d['kind']}'), color: d['connected'] == true ? Colors.green : null),
                      title: Text('${d['name']}'),
                      subtitle: Text([
                        '${d['address']}',
                        if (d['connected'] == true) 'verbunden',
                        if (d['bonded'] != true) 'nicht mehr gekoppelt',
                      ].join(' · ')),
                      trailing: a.get<String>('btAddress', '').toUpperCase() == '${d['address']}'.toUpperCase()
                          ? const Icon(Icons.check_circle, color: Colors.green)
                          : const Icon(Icons.radio_button_unchecked),
                      onTap: () {
                        a.set('btAddress', '${d['address']}');
                        a.set('btName', '${d['name']}');
                        if (!a.get<bool>('btAutostart', false)) a.set('btAutostart', true);
                      },
                    ),
              ],
            ),
          _switch('btAutostop', 'Beenden, wenn die Verbindung getrennt wird'),
          const Padding(
            padding: EdgeInsets.symmetric(horizontal: 16),
            child: Text(
              'Für den Autostart braucht die App: Bluetooth, Overlay, Standort „Immer erlauben“ und am besten '
              '„Akku-Optimierung aus“ (siehe Tab Fahren).',
              style: TextStyle(fontSize: 12),
            ),
          ),

          // ----------------------------------------------------------------
          _header('Daten'),
          ListTile(
            title: const Text('Länder für Blitzerdaten'),
            subtitle: Wrap(spacing: 6, children: [
              for (final c in const ['DE', 'AT', 'CH', 'IT', 'CZ', 'PL', 'NL', 'BE', 'LU', 'DK', 'FR'])
                FilterChip(
                  label: Text(c),
                  selected: dataC.contains(c),
                  onSelected: (v) {
                    final l = [...dataC];
                    v ? l.add(c) : l.remove(c);
                    if (l.isNotEmpty) a.set('dataCountries', l);
                  },
                ),
            ]),
          ),
          const Padding(
            padding: EdgeInsets.symmetric(horizontal: 16),
            child: Text('Nach Änderung im Tab Fahren „Blitzer aktualisieren“ antippen.', style: TextStyle(fontSize: 12)),
          ),
          ListTile(
            title: const Text('Hotspot-Daten (Repo-URL)'),
            subtitle: Text(a.get<String>('hotspotUrl', '')),
            trailing: const Icon(Icons.edit),
            onTap: () => _editText('hotspotUrl', 'URL des data-Ordners'),
          ),
          ListTile(
            title: const Text('GitHub-Token (nur bei privatem Repo)'),
            subtitle: Text(a.get<String>('githubToken', '').isEmpty ? 'nicht gesetzt' : 'gesetzt'),
            trailing: const Icon(Icons.edit),
            onTap: () => _editText('githubToken', 'GitHub-Token (Lesezugriff)', obscure: true),
          ),

          // ----------------------------------------------------------------
          _header('Quellen'),
          ListTile(
            dense: true,
            title: const Text('Blitzer, Tempolimits, Karte: © OpenStreetMap-Mitwirkende (ODbL)'),
            onTap: () => openUrl('https://www.openstreetmap.org/copyright'),
          ),
          const ListTile(dense: true, title: Text('Stau Autobahn: Autobahn GmbH des Bundes')),
          const ListTile(
              dense: true,
              title: Text('Gefahrenstellen: Unfallatlas, © Statistische Ämter des Bundes und der Länder, dl-de/by-2-0')),
          const ListTile(dense: true, title: Text('Messstellen: Pressemeldungen der Polizei (presseportal.de)')),
          const ListTile(dense: true, title: Text('Routing: OSRM · Ortssuche: Photon (komoot)')),
        ],
      ),
    );
  }

  Future<void> _editText(String k, String title, {bool obscure = false}) async {
    final c = TextEditingController(text: a.get<String>(k, ''));
    final r = await showDialog<String>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(title),
        content: TextField(controller: c, obscureText: obscure, autofocus: true),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('Abbrechen')),
          FilledButton(onPressed: () => Navigator.pop(ctx, c.text.trim()), child: const Text('Speichern')),
        ],
      ),
    );
    if (r != null) a.set(k, r);
  }
}

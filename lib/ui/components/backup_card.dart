import 'dart:async';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../core/app_instances.dart' as api;
import '../../crypto/contact_card_codec.dart' show RipploError;
import '../../data/backup_metadata.dart' show groupCode;
import '../../translations.dart';
import '../../mesh/native_mesh_bridge.dart' as bridge;
import '../ui_request_state.dart';
import '../shared_widgets.dart';
import 'fractional_text_and_section_head.dart';

String localeDateTime(int ms, [String? loc]) {
  final d = DateTime.fromMillisecondsSinceEpoch(ms);
  String two(int v) => v.toString().padLeft(2, '0');
  final clock = '${two(d.minute)}:${two(d.second)}';
  if ((loc ?? locale.value) == 'pl') {
    return '${two(d.day)}.${two(d.month)}.${d.year}, ${two(d.hour)}:$clock';
  }
  final h = d.hour % 12 == 0 ? 12 : d.hour % 12;
  return '${d.month}/${d.day}/${d.year}, $h:$clock ${d.hour < 12 ? 'AM' : 'PM'}';
}

class BackupCard extends StatefulWidget implements Margined {
  const BackupCard({super.key, this.mesh, this.backupMeta, this.onRestored});

  final VoidCallback? onRestored;
  final bridge.Mesh? mesh;
  final Map<String, Object?> Function()? backupMeta;

  @override
  double get marginTop => 16;

  @override
  double get marginBottom => kCardMarginBottom;

  @override
  State<BackupCard> createState() => _BackupCardState();
}

class _BackupCardState extends State<BackupCard> {
  Map<String, Object?> _status = const {
    'enabled': false,
    'lastAt': 0,
    'folder': null,
  };
  String? _step;
  String _code = '';
  bool _setup = false;
  String _check = '';
  bool _busy = false;
  final _input = TextEditingController();
  final _restoreCode = TextEditingController();
  final _saveUser = TextEditingController(text: 'Ripplo');
  final _saveCode = TextEditingController();
  final _saveNode = FocusNode();
  final _userNode = FocusNode();
  String _restoreError = '';

  bridge.Mesh get _mesh => widget.mesh ?? bridge.mesh;

  List<String> get _groups => [
    for (final m in RegExp(r'.{1,5}').allMatches(_code)) m.group(0)!,
  ];

  @override
  void initState() {
    super.initState();
    if (_mesh.isNative) _refresh();
  }

  @override
  void dispose() {
    _input.dispose();
    _restoreCode.dispose();
    _saveUser.dispose();
    _saveCode.dispose();
    _saveNode.dispose();
    _userNode.dispose();
    _saveTimer?.cancel();
    super.dispose();
  }

  Future<void> _refresh() async {
    try {
      final s = await _mesh.backupStatus();
      if (mounted) setState(() => _status = s);
    } catch (_) {
      return;
    }
  }

  Future<void> _run(Future<void> Function() fn) async {
    setState(() => _busy = true);
    try {
      await fn();
    } catch (e) {
      final code = e is bridge.MeshError ? e.code : null;
      if (code != 'cancelled') {
        toast(t(code == 'auth_failed' ? 'bk_auth_failed' : 'bk_failed'));
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  void _close() => setState(() {
    _saveTimer?.cancel();
    _step = null;
    _code = '';
    _check = '';
    _input.clear();
    _restoreCode.clear();
    _restoreError = '';
  });

  bool get _restoreOk =>
      _restoreCode.text.replaceAll(RegExp(r'\D'), '').length == 30 && !_busy;

  void _askRestore() => ui.confirm = ConfirmRequest(
    title: t('restoreFromBackup'),
    text: t('restoreOverwrite'),
    ok: t('continue'),
    danger: true,
    onOk: () => setState(() => _step = 'restore'),
  );

  void _onRestoreCode(String v) {
    final g = groupCode(v);
    if (g != v) {
      _restoreCode.value = TextEditingValue(
        text: g,
        selection: TextSelection.collapsed(offset: g.length),
      );
    }
    setState(() => _restoreError = '');
  }

  Future<void> _restore() async {
    if (!_restoreOk) return;
    setState(() {
      _busy = true;
      _restoreError = '';
    });
    try {
      await api.restoreBackup(_restoreCode.text.replaceAll(RegExp(r'\D'), ''));
      if (!mounted) return;
      _close();
      widget.onRestored?.call();
    } catch (e) {
      final code = e is bridge.MeshError
          ? e.code
          : e is RipploError
          ? e.code
          : null;
      if (mounted && code != 'cancelled') {
        setState(
          () => _restoreError = t(
            const ['bad_code', 'bad_file', 'need_factor'].contains(code)
                ? 'bk_$code'
                : 'bk_failed',
          ),
        );
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Widget _restoreButton() => RBtn(
    text: t('restoreFromBackup'),
    kind: RBtnKind.ghost,
    block: true,
    onTap: _busy ? null : _askRestore,
  );

  Future<void> _enable() => _run(() async {
    final code = await _mesh.backupEnable();
    setState(() {
      _code = code;
      _setup = true;
      _step = 'code';
    });
    _autoSave();
    await _refresh();
  });

  Future<void> _show() => _run(() async {
    final code = await _mesh.backupShowCode();
    setState(() {
      _code = code;
      _setup = false;
      _step = 'code';
    });
    _autoSave();
  });

  void _wrote() => setState(() {
    _saveTimer?.cancel();
    _check = '';
    _input.clear();
    _step = 'check';
  });

  void _verify() {
    if (_check.replaceAll(RegExp(r'\D'), '') != _groups.last) {
      toast(t('codeMismatch'));
      return;
    }
    setState(() {
      _code = '';
      _step = 'folder';
    });
  }

  Future<void> _folder() => _run(() async {
    await _mesh.backupChooseFolder();
    _close();
    await _refresh();
  });

  Future<void> _now() => _run(() async {
    if (!await _mesh.authenticate(t('unlockReason'))) return;
    await _mesh.backupCreate('now', widget.backupMeta?.call() ?? const {});
    toast(t('backupDone'));
    await _refresh();
  });

  void _off() => ui.confirm = ConfirmRequest(
    title: t('backupOff'),
    text: t('backupOffConfirm'),
    ok: t('backupOff'),
    danger: true,
    onOk: () => _run(() async {
      await _mesh.backupDisable();
      await _refresh();
    }),
  );

  Widget _bold(String text) => Text(
    text,
    style: rs(context, RipploText.body.copyWith(fontWeight: FontWeight.w700)),
  );

  Widget _hint(String text) =>
      Text(text, style: rs(context, RipploText.rowHint, context.rc.text2));

  Widget _acts(List<Widget> kids) => Row(
    children: gapped([for (final k in kids) Expanded(child: k)], kRowGap),
  );

  Widget _stack(List<Widget> kids) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: gapped(kids, 12, vertical: true),
  );

  Widget _codeGrid() {
    final c = context.rc;
    return Semantics(
      label: t('codeTitle'),
      child: Container(
        padding: const EdgeInsets.symmetric(vertical: 14, horizontal: 12),
        alignment: Alignment.center,
        decoration: BoxDecoration(
          color: c.surface2,
          borderRadius: BorderRadius.circular(12),
        ),
        child: SelectableText(
          _groups.join(' '),
          textAlign: TextAlign.center,
          style: monoStyle(
            context,
            const TextStyle(
              fontSize: 20,
              height: 1.5,
              fontWeight: FontWeight.w600,
            ),
          ),
        ),
      ),
    );
  }

  Timer? _saveTimer;

  void _autoSave() => WidgetsBinding.instance.addPostFrameCallback((_) {
    if (mounted && _step == 'code') _saveToManager();
  });

  void _later(int ms, void Function() fn) {
    _saveTimer = Timer(Duration(milliseconds: ms), () {
      if (mounted && _step == 'code') fn();
    });
  }

  void _saveToManager() {
    _userNode.requestFocus();
    _later(150, () {
      _saveNode.requestFocus();
      _later(150, () {
        final text = _groups.join(' ');
        _saveCode.value = TextEditingValue(
          text: text,
          selection: TextSelection.collapsed(offset: text.length),
        );
        _later(300, () => TextInput.finishAutofillContext(shouldSave: true));
      });
    });
  }

  TextInputFormatter _lock(String Function() value) =>
      TextInputFormatter.withFunction(
        (old, next) => next.text == value() || next.text.isEmpty ? next : old,
      );

  Widget _saveFields() => AutofillGroup(
    child: _stack([
      ExcludeSemantics(
        child: IgnorePointer(
          child: SizedBox(
            height: 1,
            child: OverflowBox(
              alignment: Alignment.topCenter,
              minHeight: 0,
              maxHeight: 160,
              child: Opacity(
                opacity: 0,
                child: _stack([
                  RField(
                    controller: _saveUser,
                    focusNode: _userNode,
                    autofillHints: const [AutofillHints.username],
                    inputFormatters: [_lock(() => _saveUser.text)],
                  ),
                  RField(
                    controller: _saveCode,
                    focusNode: _saveNode,
                    obscure: true,
                    keyboardType: TextInputType.visiblePassword,
                    autofillHints: const [AutofillHints.newPassword],
                    inputFormatters: [_lock(() => _groups.join(' '))],
                  ),
                ]),
              ),
            ),
          ),
        ),
      ),
    ]),
  );

  Future<void> _copyCode() async {
    await Clipboard.setData(ClipboardData(text: _code));
    toast(t('codeCopied'));
  }

  List<Widget> _body() {
    if (!_mesh.isNative) {
      return [
        Padding(
          padding: const EdgeInsets.symmetric(vertical: 8),
          child: FracText(
            t('backupWeb'),
            rs(context, RipploText.rowHint, context.rc.text2),
            dy: -2,
          ),
        ),
      ];
    }
    switch (_step) {
      case 'code':
        return [
          _bold(t('codeTitle')),
          const SizedBox(height: 12),
          _codeGrid(),
          const SizedBox(height: 12),
          RBtn(
            text: t('codeCopy'),
            block: true,
            kind: RBtnKind.ghost,
            onTap: _copyCode,
          ),
          const SizedBox(height: 12),
          _saveFields(),
          const SizedBox(height: 12),
          if (_setup) ...[
            _hint(t('codeWarn')),
            const SizedBox(height: 12),
            RBtn(text: t('codeWritten'), block: true, onTap: _wrote),
          ] else
            RBtn(text: t('done'), block: true, onTap: _close),
        ];
      case 'check':
        return [
          _stack([
            _bold(t('codeCheckTitle')),
            _hint(t('codeCheckHint')),
            RField(
              controller: _input,
              maxLength: 5,
              keyboardType: TextInputType.number,
              label: t('codeCheckTitle'),
              onChanged: (v) => setState(() => _check = v),
              onSubmitted: (_) => _verify(),
            ),
            _acts([
              RBtn(
                text: t('back'),
                kind: RBtnKind.ghost,
                block: true,
                onTap: () => setState(() => _step = 'code'),
              ),
              RBtn(
                text: t('continue'),
                block: true,
                onTap: _check.length < 5 ? null : _verify,
              ),
            ]),
          ]),
        ];
      case 'restore':
        return [
          _stack([
            _bold(t('restoreFromBackup')),
            _hint(t('restoreHint')),
            RField(
              controller: _restoreCode,
              hint: t('recoveryCode'),
              label: t('recoveryCode'),
              keyboardType: TextInputType.number,
              autofillHints: const [AutofillHints.password],
              onChanged: _onRestoreCode,
              onSubmitted: (_) => _restore(),
            ),
            if (_restoreError.isNotEmpty)
              Text(
                _restoreError,
                style: rs(context, RipploText.body, context.rc.danger),
              ),
            _acts([
              RBtn(
                text: t('back'),
                kind: RBtnKind.ghost,
                block: true,
                onTap: _busy ? null : _close,
              ),
              RBtn(
                text: t('restore'),
                block: true,
                onTap: _restoreOk ? _restore : null,
              ),
            ]),
          ]),
        ];
      case 'folder':
        return [
          _stack([
            _bold(t('folderTitle')),
            _hint(t('folderHint')),
            _acts([
              RBtn(
                text: t('notNow'),
                kind: RBtnKind.ghost,
                block: true,
                onTap: _close,
              ),
              RBtn(
                text: t('chooseFolder'),
                block: true,
                onTap: _busy ? null : _folder,
              ),
            ]),
          ]),
        ];
    }
    if (_status['enabled'] != true) {
      return [
        _stack([
          _hint(t('backupIntro')),
          RBtn(
            text: t('backupEnable'),
            block: true,
            onTap: _busy ? null : _enable,
          ),
          _restoreButton(),
        ]),
      ];
    }
    final lastAt = _status['lastAt'];
    final folder = _status['folder'];
    final body = rs(context, RipploText.body);
    return [
      _stack([
        Text.rich(
          TextSpan(
            style: body,
            children: [
              TextSpan(
                text: lastAt is num && lastAt != 0
                    ? t('backupLast', {'time': localeDateTime(lastAt.toInt())})
                    : t('backupNever'),
              ),
              const TextSpan(text: '\n'),
              TextSpan(
                text: folder is String && folder.isNotEmpty
                    ? t('backupFolder', {'name': folder})
                    : t('backupNoFolder'),
                style: rs(context, RipploText.rowHint, context.rc.text2),
              ),
            ],
          ),
        ),
        _hint(t('codeWarn')),
        _acts([
          RBtn(text: t('backupNow'), block: true, onTap: _busy ? null : _now),
          RBtn(
            text: t('chooseFolder'),
            kind: RBtnKind.ghost,
            block: true,
            onTap: _busy ? null : _folder,
          ),
        ]),
        _acts([
          RBtn(
            text: t('showCode'),
            kind: RBtnKind.ghost,
            block: true,
            onTap: _busy ? null : _show,
          ),
          RBtn(
            text: t('backupOff'),
            kind: RBtnKind.danger,
            block: true,
            onTap: _busy ? null : _off,
          ),
        ]),
        _restoreButton(),
      ]),
    ];
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: locale,
    builder: (context, _) => RBlock(
      children: [
        SectionHead(t('backup')),
        RCard(
          pad: true,
          children: [
            Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: _body(),
            ),
          ],
        ),
      ],
    ),
  );
}

import 'package:image_picker/image_picker.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'ui/components/add_contact_sheet.dart';
import 'ui/components/app_icon.dart';
import 'ui/components/call_overlay.dart';
import 'ui/components/confirm_sheet.dart';
import 'ui/components/lock_overlay.dart';
import 'ui/components/new_chat_sheet.dart';
import 'ui/components/share_sheet.dart';
import 'core/app_state.dart';
import 'translations.dart';
import 'navigation_stack.dart';
import 'data/backup_metadata.dart';
import 'services/app_lock.dart';
import 'ui/theme.dart';
import 'services/app_updater.dart';
import 'ui/ui_request_state.dart';
import 'ui/shared_widgets.dart';
import 'util/avatar_image_processing.dart';
import 'util/js_compat.dart' as js;
import 'ui/views/conversation_view.dart';
import 'ui/views/chat_list_view.dart';
import 'ui/views/contact_profile_view.dart';
import 'ui/views/permissions_gate_view.dart';
import 'ui/views/onboarding_view.dart';
import 'ui/views/nearby_people_view.dart';
import 'ui/views/settings_view.dart';

Future<String?> pickAvatar() async {
  final f = await ImagePicker().pickImage(source: ImageSource.gallery);
  if (f == null) return null;
  final bytes = await f.readAsBytes();
  return makeAvatar(bytes);
}

class RipploApp extends StatefulWidget {
  const RipploApp({
    super.key,
    required this.theme,
    required this.state,
    required this.lock,
    required this.router,
    this.granted = false,
    this.onGranted,
    this.onRestored,
    this.updater,
    this.live = true,
    this.onPickAvatar = pickAvatar,
  });

  final ThemeController theme;
  final RipploState state;
  final AppLock lock;
  final RipploRouter router;
  final bool granted;
  final Future<void> Function()? onGranted;
  final VoidCallback? onRestored;
  final Updater? updater;
  final bool live;
  final Future<String?> Function() onPickAvatar;

  @override
  State<RipploApp> createState() => _RipploAppState();
}

class _RipploAppState extends State<RipploApp> {
  late final _RipploDelegate _delegate = _RipploDelegate(() => widget);
  final _parser = _RipploParser();

  @override
  void dispose() {
    _delegate.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = widget.theme;
    return ListenableBuilder(
      listenable: theme,
      builder: (context, _) => MaterialApp.router(
        title: 'Ripplo',
        debugShowCheckedModeBanner: false,
        theme: theme.themeData.copyWith(
          pageTransitionsTheme: const PageTransitionsTheme(
            builders: {
              TargetPlatform.android: PredictiveBackPageTransitionsBuilder(),
            },
          ),
        ),
        routerDelegate: _delegate,
        routeInformationParser: _parser,
        builder: (context, navigator) => AnnotatedRegion<SystemUiOverlayStyle>(
          value: SystemUiOverlayStyle(
            statusBarColor: const Color(0x00000000),
            systemNavigationBarColor: const Color(0x00000000),
            statusBarIconBrightness: theme.isLight
                ? Brightness.dark
                : Brightness.light,
            systemNavigationBarIconBrightness: theme.isLight
                ? Brightness.dark
                : Brightness.light,
          ),
          child: Material(
            color: theme.colors.bg,
            child: _Shell(app: widget, navigator: navigator),
          ),
        ),
      ),
    );
  }
}

class _RipploParser extends RouteInformationParser<Object> {
  @override
  Future<Object> parseRouteInformation(RouteInformation info) =>
      SynchronousFuture<Object>(Object());
}

class _RipploDelegate extends RouterDelegate<Object>
    with ChangeNotifier, PopNavigatorRouterDelegateMixin<Object> {
  _RipploDelegate(this._app) {
    _app().router.addListener(notifyListeners);
  }

  final RipploApp Function() _app;

  @override
  final navigatorKey = GlobalKey<NavigatorState>();

  @override
  Future<void> setNewRoutePath(Object configuration) async {}

  @override
  void dispose() {
    _app().router.removeListener(notifyListeners);
    super.dispose();
  }

  Page<void> _page(RipploApp a, int i, String l) {
    final key = ValueKey('$i$l');
    final guarded = _Guard(child: _view(a, l, ValueKey(l)));
    final child = RipploRouter.tabs.contains(l)
        ? _TabSwipe(router: a.router, loc: l, child: guarded)
        : guarded;
    return l == '/'
        ? _HomePage(key: key, name: l, child: child)
        : RipploRouter.tabs.contains(l)
        ? _TabPage(key: key, name: l, child: child)
        : MaterialPage<void>(key: key, name: l, child: child);
  }

  @override
  Widget build(BuildContext context) {
    final a = _app();
    final stack = a.router.stack;
    return Navigator(
      key: navigatorKey,
      pages: [for (var i = 0; i < stack.length; i++) _page(a, i, stack[i])],
      onDidRemovePage: (_) => a.router.popped(),
    );
  }
}

class _HomePage extends Page<void> {
  const _HomePage({super.key, super.name, required this.child});

  final Widget child;

  @override
  Route<void> createRoute(BuildContext context) => PageRouteBuilder<void>(
    settings: this,
    transitionDuration: Duration.zero,
    reverseTransitionDuration: Duration.zero,
    pageBuilder: (context, _, _) => child,
  );
}

// A tab opens instantly but leaves with the predictive back animation.
class _TabPage extends Page<void> {
  const _TabPage({super.key, super.name, required this.child});

  final Widget child;

  @override
  Route<void> createRoute(BuildContext context) =>
      _TabRoute(settings: this, builder: (context) => child);
}

class _TabRoute extends MaterialPageRoute<void> {
  _TabRoute({super.settings, required super.builder});

  @override
  Duration get transitionDuration => kMotion;

  @override
  Widget buildTransitions(
    BuildContext context,
    Animation<double> animation,
    Animation<double> secondaryAnimation,
    Widget child,
  ) => FadeTransition(
    opacity: CurvedAnimation(parent: animation, curve: kMotionCurve),
    child: super.buildTransitions(
      context,
      animation,
      secondaryAnimation,
      child,
    ),
  );
}

// A horizontal swipe on a tab moves along the row: left goes to the next tab,
// right goes back to the previous one.
class _TabSwipe extends StatelessWidget {
  const _TabSwipe({
    required this.router,
    required this.loc,
    required this.child,
  });

  final RipploRouter router;
  final String loc;
  final Widget child;

  @override
  Widget build(BuildContext context) => GestureDetector(
    behavior: HitTestBehavior.translucent,
    onHorizontalDragEnd: (d) {
      if (ui.hasSheet || router.location != loc) return;
      final v = d.primaryVelocity ?? 0;
      final i = RipploRouter.order.indexOf(loc);
      if (v < -400 && i < RipploRouter.order.length - 1) {
        router.push(RipploRouter.order[i + 1]);
      } else if (v > 400 && i > 0) {
        router.back();
      }
    },
    child: child,
  );
}

class _Guard extends StatelessWidget {
  const _Guard({required this.child});

  final Widget child;

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: ui,
    builder: (context, _) => PopScope(
      canPop: !ui.hasSheet,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop && ui.hasSheet) ui.closeTop();
      },
      child: child,
    ),
  );
}

Widget _view(RipploApp a, String location, Key key) {
  final router = a.router;
  final state = a.state;
  const chatPrefix = '/chat/';
  const contactPrefix = '/contact/';
  if (location.startsWith(chatPrefix) && location.length > chatPrefix.length) {
    return ChatView(
      key: key,
      id: location.substring(chatPrefix.length),
      state: state,
      live: a.live,
      onBack: router.back,
      onOpenContact: router.contact,
    );
  }
  if (location.startsWith(contactPrefix) &&
      location.length > contactPrefix.length) {
    return ContactView(
      key: key,
      id: location.substring(contactPrefix.length),
      state: state,
      live: a.live,
      onBack: router.back,
      onDeleted: () => router.replace('/'),
    );
  }
  switch (location) {
    case '/people':
      return PeopleView(key: key, state: state, live: a.live);
    case '/settings':
      return SettingsView(
        key: key,
        theme: a.theme,
        state: state,
        backupMeta: () => backupMeta(state, state.update.current),
        onCheckUpdate: a.updater == null
            ? null
            : (manual) => a.updater!.checkUpdate(manual),
        onInstall: a.updater?.install,
        onSetAppLock: (on) => a.lock.setAppLock(on),
        onPickAvatar: a.onPickAvatar,
        onRestored: a.onRestored,
      );
    default:
      return ChatsView(
        key: key,
        state: state,
        onOpenSettings: () => router.push('/settings'),
        onOpenChat: router.chat,
      );
  }
}

class _Shell extends StatefulWidget {
  const _Shell({required this.app, required this.navigator});

  final RipploApp app;
  final Widget? navigator;

  @override
  State<_Shell> createState() => _ShellState();
}

class _ShellState extends State<_Shell> {
  late bool _granted = widget.app.granted;
  late final OverlayEntry _entry = OverlayEntry(builder: (_) => _body());

  RipploApp get _a => widget.app;
  RipploState get _state => _a.state;
  RipploRouter get _router => _a.router;

  @override
  void didUpdateWidget(_Shell old) {
    super.didUpdateWidget(old);
    _entry.markNeedsBuild();
  }

  @override
  void dispose() {
    _entry.remove();
    _entry.dispose();
    super.dispose();
  }

  Future<void> _grant() async {
    if (_granted) return;
    setState(() => _granted = true);
    _entry.markNeedsBuild();
    await _a.onGranted?.call();
  }

  Widget _splash() => ScrollCenter(
    children: [Semantics(liveRegion: true, child: const Text('Ripplo…'))],
  );

  Widget _tabs() => ListenableBuilder(
    listenable: locale,
    builder: (context, _) => RTabBar(
      navLabel: t('navigation'),
      alertLabel: t('attention'),
      current: _router.location,
      onSelect: _router.push,
      items: [
        RTabItem(path: '/', icon: LucideIcons.messageCircle, label: t('chats')),
        RTabItem(path: '/people', icon: LucideIcons.users, label: t('people')),
        RTabItem(
          path: '/settings',
          icon: LucideIcons.settings,
          label: t('settings'),
          alert:
              _state.update.available || _state.integrity.status == 'mismatch',
        ),
      ],
    ),
  );

  Widget _content() {
    if (!_granted) return GateView(onGranted: () => js.fire(_grant()));
    if (!_state.ready || _state.lockedCall) return _splash();
    if (_state.needsOnboarding) {
      return OnboardingView(onRestored: _a.onRestored);
    }
    return Stack(
      fit: StackFit.expand,
      children: [
        widget.navigator ?? const SizedBox.shrink(),
        if (!_router.full) _tabs(),
        AddContactSheet(state: _state, onOpenContact: _router.contact),
        NewChatSheet(state: _state, onOpenChat: _router.chat),
        if (!_a.lock.locked)
          ShareSheet(state: _state, onOpenChat: _router.chat),
      ],
    );
  }

  Widget _body() => ListenableBuilder(
    listenable: Listenable.merge([_router, ui]),
    builder: (context, _) => Stack(
      fit: StackFit.expand,
      children: [
        ListenableBuilder(
          listenable: Listenable.merge([_state, _a.lock, _router]),
          builder: (context, _) => _content(),
        ),
        ListenableBuilder(
          listenable: _state,
          builder: (context, _) => _state.lockedCall
              ? const SizedBox.shrink()
              : const ConfirmSheet(),
        ),
        ListenableBuilder(
          listenable: _state,
          builder: (context, _) => _state.ready
              ? CallOverlay(state: _state)
              : const SizedBox.shrink(),
        ),
        ListenableBuilder(
          listenable: Listenable.merge([_state, _a.lock]),
          builder: (context, _) => _a.lock.showLock
              ? LockOverlay(
                  busy: _a.lock.busy,
                  onUnlock: () => js.fire(_a.lock.unlock()),
                )
              : const SizedBox.shrink(),
        ),
        ListenableBuilder(
          listenable: Listenable.merge([_state, ui]),
          builder: (context, _) => _state.lockedCall
              ? const SizedBox.shrink()
              : RToast(text: ui.toastText),
        ),
      ],
    ),
  );

  @override
  Widget build(BuildContext context) => Overlay(initialEntries: [_entry]);
}

import 'package:flutter/foundation.dart';

class RipploRouter extends ChangeNotifier {
  RipploRouter([String start = '/']) : _stack = [start];

  final List<String> _stack;

  List<String> get stack => List.unmodifiable(_stack);
  String get location => _stack.last;
  bool get canBack => _stack.length > 1;
  bool get full => chatId != null || contactId != null;
  String? get chatId => _id('/chat/');
  String? get contactId => _id('/contact/');

  String? _id(String prefix) {
    final l = location;
    return l.startsWith(prefix) && l.length > prefix.length
        ? l.substring(prefix.length)
        : null;
  }

  static const tabs = {'/', '/people', '/settings'};

  // Tabs are siblings, not a history: the stack is [home] or [home, tab], so
  // back from any tab returns to the chats list and nothing piles up.
  void push(String to) {
    if (to == location) return;
    if (tabs.contains(to) && tabs.contains(location)) {
      if (to == '/') {
        _stack
          ..clear()
          ..add('/');
      } else if (location == '/') {
        _stack.add(to);
      } else {
        _stack[_stack.length - 1] = to;
      }
    } else {
      _stack.add(to);
    }
    notifyListeners();
  }

  void replace(String to) {
    _stack[_stack.length - 1] = to;
    notifyListeners();
  }

  void back() {
    if (canBack) {
      _stack.removeLast();
    } else if (location != '/') {
      _stack[0] = '/';
    } else {
      return;
    }
    notifyListeners();
  }

  void popped() {
    if (canBack) {
      _stack.removeLast();
      notifyListeners();
    }
  }

  void chat(String id) => push('/chat/$id');
  void contact(String id) => push('/contact/$id');
}

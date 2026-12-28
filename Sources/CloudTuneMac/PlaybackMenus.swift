import AppKit
import CloudTuneCore
import CloudTuneUI

/// Target of a closure-backed menu item. It also keeps the title, checkmark and enabled state current,
/// both in the main menu (validated by AppKit) and in the Dock and status menus (built for each showing).
@MainActor
private final class MenuAction: NSObject, NSMenuItemValidation {
    let title: () -> String
    let isOn: () -> Bool
    let isAvailable: () -> Bool
    let run: () -> Void

    init(title: @escaping () -> String, isOn: @escaping () -> Bool, isAvailable: @escaping () -> Bool, run: @escaping () -> Void) {
        self.title = title
        self.isOn = isOn
        self.isAvailable = isAvailable
        self.run = run
    }

    @objc func runClosure() {
        run()
    }

    func validateMenuItem(_ menuItem: NSMenuItem) -> Bool {
        menuItem.title = title()
        menuItem.state = isOn() ? .on : .off
        return isAvailable()
    }
}

@MainActor
extension NSMenuItem {
    static func action(
        _ title: @autoclosure @escaping () -> String,
        key: String = "",
        modifiers: NSEvent.ModifierFlags = .command,
        isOn: @autoclosure @escaping () -> Bool = false,
        isAvailable: @autoclosure @escaping () -> Bool = true,
        run: @escaping () -> Void
    ) -> NSMenuItem {
        let action = MenuAction(title: title, isOn: isOn, isAvailable: isAvailable, run: run)
        let item = NSMenuItem(title: title(), action: #selector(MenuAction.runClosure), keyEquivalent: key)
        item.keyEquivalentModifierMask = modifiers
        item.target = action
        item.representedObject = action // menu items hold their target weakly
        item.isEnabled = action.validateMenuItem(item)
        return item
    }
}

extension NSMenu {
    /// A menu whose items were built for this one showing, so their state is already right.
    @MainActor
    static func snapshot(_ items: [NSMenuItem]) -> NSMenu {
        let menu = NSMenu()
        menu.autoenablesItems = false
        menu.items = items
        return menu
    }
}

@MainActor
extension CloudTuneViewModel {
    func nowPlayingMenuItems() -> [NSMenuItem] {
        let title = isAuthenticated ? nowPlayingTitle ?? "尚未选择曲目" : "未登录"
        let artist = nowPlayingMetadata?.artist?.trimmedNilIfEmpty ?? currentTrack?.displayArtist
        return [title, artist].compactMap { $0 }.map { line in
            let item = NSMenuItem(title: line, action: nil, keyEquivalent: "")
            item.isEnabled = false
            return item
        } + [.separator()]
    }

    /// `withShortcuts` is for the main menu; the others only repeat the actions.
    func playbackMenuItems(withShortcuts: Bool) -> [NSMenuItem] {
        let key = { (key: String) in withShortcuts ? key : "" }
        return [
            NSMenuItem.action(
                self.isPlaying || self.isPlaybackPending ? "暂停" : "播放",
                key: key(" "),
                modifiers: [],
                isAvailable: self.isAuthenticated
                    && (!withShortcuts || MacShortcutFocusGuard.shouldAllowSingleKeyPlaybackShortcut(in: NSApp.keyWindow))
            ) { Task { await self.togglePlayback() } },
            NSMenuItem.action(
                "上一首",
                key: key(String(UnicodeScalar(NSLeftArrowFunctionKey)!)),
                isAvailable: self.isAuthenticated && self.canSkipPrevious
            ) { Task { await self.playAdjacent(direction: -1) } },
            NSMenuItem.action(
                "下一首",
                key: key(String(UnicodeScalar(NSRightArrowFunctionKey)!)),
                isAvailable: self.isAuthenticated && self.canSkipNext
            ) { Task { await self.playAdjacent(direction: 1) } },
            NSMenuItem.action(
                "随机播放",
                key: key("s"),
                modifiers: [.command, .option],
                isOn: self.shuffle,
                isAvailable: self.isAuthenticated
            ) { self.toggleShuffle() }
        ]
    }

    func volumeMenuItems(withShortcuts: Bool) -> [NSMenuItem] {
        let key = { (key: Int) in withShortcuts ? String(UnicodeScalar(key)!) : "" }
        return [
            NSMenuItem.action("增大音量", key: key(NSUpArrowFunctionKey), isAvailable: self.volume < 0.999) {
                self.setVolume(self.volume + 0.1)
            },
            NSMenuItem.action("减小音量", key: key(NSDownArrowFunctionKey), isAvailable: self.volume > 0.001) {
                self.setVolume(self.volume - 0.1)
            },
            NSMenuItem.action(self.isMuted ? "取消静音" : "静音") { self.toggleMute() }
        ]
    }

    func loopModeMenuItem() -> NSMenuItem {
        let item = NSMenuItem(title: "循环模式", action: nil, keyEquivalent: "")
        item.isEnabled = isAuthenticated
        item.submenu = .snapshot([(LoopMode.off, "不循环"), (.all, "列表循环"), (.one, "单曲循环")].map { mode, title in
            NSMenuItem.action(title, isOn: self.loopMode == mode, isAvailable: self.isAuthenticated) { self.loopMode = mode }
        })
        return item
    }
}

#if os(macOS)
import AppKit
import CloudTuneCore
import SwiftUI

/// Borderless floating window that can still become key/main so standard shortcuts
/// (`⌘W`, Space play/pause) and background dragging work identically to titled windows.
package final class KeyableBorderlessWindow: NSWindow {
    override package var canBecomeKey: Bool { true }
    override package var canBecomeMain: Bool { true }
}

/// Single source of truth for macOS production window/popover chrome and appearance,
/// shared between `CloudTuneMacApp` and `CloudTuneUITests` / `SnapshotRenderer`.
package enum MacWindowChrome {
    package static let mainWindowDefaultSize = NSSize(width: 1460, height: 930)
    package static let mainWindowMinSize = NSSize(width: 900, height: 620)
    package static let menuBarPopoverWidth: CGFloat = 316
    package static let preferencesWindowWidth: CGFloat = 520
    package static let preferencesWindowMinHeight: CGFloat = 480

    package static func effectiveMainWindowColorScheme(
        isAuthenticated: Bool,
        isShowingFullScreenPlayer: Bool,
        preference: AppearanceMode
    ) -> ColorScheme? {
        if isAuthenticated && isShowingFullScreenPlayer {
            return .dark
        }
        return preference.preferredColorScheme
    }

    package static func resolvedAppearance(for preference: AppearanceMode) -> NSAppearance? {
        switch preference {
        case .system:
            return nil
        case .light:
            return NSAppearance(named: .aqua)
        case .dark:
            return NSAppearance(named: .darkAqua)
        }
    }

    package static func resolvedMainWindowAppearance(
        isAuthenticated: Bool,
        isShowingFullScreenPlayer: Bool,
        preference: AppearanceMode
    ) -> NSAppearance? {
        if isAuthenticated && isShowingFullScreenPlayer {
            return NSAppearance(named: .darkAqua)
        }
        return resolvedAppearance(for: preference)
    }

    @MainActor
    package static func applyMainWindowAppearance(
        to window: NSWindow?,
        viewModel: CloudTuneViewModel
    ) {
        window?.appearance = resolvedMainWindowAppearance(
            isAuthenticated: viewModel.isAuthenticated,
            isShowingFullScreenPlayer: viewModel.isShowingFullScreenPlayer,
            preference: viewModel.appearancePreference
        )
    }

    @MainActor
    package static func makeMainWindow(
        viewModel: CloudTuneViewModel,
        size: NSSize = mainWindowDefaultSize,
        delegate: NSWindowDelegate? = nil
    ) -> NSWindow {
        let hosting = NSHostingController(rootView: MacWorkspaceView(viewModel: viewModel))
        let window = NSWindow(contentViewController: hosting)
        window.identifier = NSUserInterfaceItemIdentifier("cloudtune.main")
        window.title = "CloudTune"
        window.titleVisibility = .hidden
        window.titlebarAppearsTransparent = true
        window.toolbarStyle = .unified
        window.styleMask = [.titled, .closable, .miniaturizable, .resizable, .fullSizeContentView]
        window.setContentSize(size)
        window.minSize = mainWindowMinSize
        window.isReleasedWhenClosed = false
        window.delegate = delegate
        applyMainWindowAppearance(to: window, viewModel: viewModel)
        return window
    }

    @MainActor
    package static func makeMenuBarPopover(
        viewModel: CloudTuneViewModel,
        animates: Bool = true,
        onToggleMiniPlayer: @escaping () -> Void = {},
        onOpenFullScreenPlayer: @escaping () -> Void = {},
        onShowMainWindow: @escaping () -> Void = {},
        onShowPreferences: @escaping () -> Void = {},
        onQuitApp: @escaping () -> Void = {},
        delegate: NSPopoverDelegate? = nil
    ) -> (popover: NSPopover, hostingController: NSHostingController<MacMenuBarPopoverView>) {
        let popover = NSPopover()
        popover.behavior = .transient
        popover.animates = animates
        popover.delegate = delegate

        let rootView = MacMenuBarPopoverView(
            viewModel: viewModel,
            usesOpaqueBackground: false,
            onToggleMiniPlayer: onToggleMiniPlayer,
            onOpenFullScreenPlayer: onOpenFullScreenPlayer,
            onShowMainWindow: onShowMainWindow,
            onShowPreferences: onShowPreferences,
            onQuitApp: onQuitApp
        )
        let hostingController = NSHostingController(rootView: rootView)
        hostingController.sizingOptions = [.preferredContentSize]
        popover.contentViewController = hostingController

        applyPopoverAppearance(
            resolvedAppearance(for: viewModel.appearancePreference),
            popover: popover,
            hostingController: hostingController
        )
        syncPopoverContentSize(popover: popover, hostingController: hostingController)
        return (popover, hostingController)
    }

    @MainActor
    package static func applyPopoverAppearance(
        _ appearance: NSAppearance?,
        popover: NSPopover,
        hostingController: NSHostingController<MacMenuBarPopoverView>
    ) {
        popover.appearance = appearance
        hostingController.view.appearance = appearance
    }

    @MainActor
    package static func syncPopoverContentSize(
        popover: NSPopover,
        hostingController: NSHostingController<MacMenuBarPopoverView>
    ) {
        hostingController.view.layoutSubtreeIfNeeded()
        let fitted = hostingController.view.fittingSize
        let width = fitted.width > 1 ? ceil(fitted.width) : menuBarPopoverWidth
        guard fitted.height > 1 else { return }
        let target = NSSize(width: width, height: ceil(fitted.height))
        if abs(hostingController.preferredContentSize.width - target.width) > 0.5
            || abs(hostingController.preferredContentSize.height - target.height) > 0.5 {
            hostingController.preferredContentSize = target
        }
        if abs(popover.contentSize.width - target.width) > 0.5
            || abs(popover.contentSize.height - target.height) > 0.5 {
            popover.contentSize = target
        }
    }

    @MainActor
    package static func makeMiniPlayerWindow(
        viewModel: CloudTuneViewModel,
        initialStyle: MacMiniPlayerStyle = .artworkSquare,
        initialDrawerExpanded: Bool = false,
        initialDrawerTab: InspectorTab = .lyrics,
        alwaysShowOverlayControls: Bool = false,
        onExpandMainWindow: @escaping () -> Void = {},
        onPreferredSizeChange: ((CGSize) -> Void)? = nil,
        delegate: NSWindowDelegate? = nil
    ) -> KeyableBorderlessWindow {
        let miniView = MacMiniPlayerView(
            viewModel: viewModel,
            initialStyle: initialStyle,
            initialDrawerExpanded: initialDrawerExpanded,
            initialDrawerTab: initialDrawerTab,
            alwaysShowOverlayControls: alwaysShowOverlayControls,
            onExpandMainWindow: onExpandMainWindow,
            onPreferredSizeChange: onPreferredSizeChange
        )
        let initialSize = miniView.preferredSize
        let hosting = NSHostingController(rootView: miniView)
        hosting.safeAreaRegions = []
        let window = KeyableBorderlessWindow(
            contentRect: NSRect(origin: .zero, size: initialSize),
            styleMask: [.borderless],
            backing: .buffered,
            defer: false
        )
        window.contentViewController = hosting
        window.styleMask = [.borderless]
        window.identifier = NSUserInterfaceItemIdentifier("cloudtune.miniplayer")
        window.title = "CloudTune 迷你播放器"
        window.isMovableByWindowBackground = true
        window.isOpaque = false
        window.backgroundColor = .clear
        window.hasShadow = true
        window.level = viewModel.isMiniPlayerPinnedOnTop ? .floating : .normal
        window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        window.setContentSize(initialSize)
        window.isReleasedWhenClosed = false
        window.delegate = delegate
        window.appearance = resolvedAppearance(for: viewModel.appearancePreference)
        return window
    }

    @MainActor
    package static func resizeMiniPlayerWindow(
        _ window: NSWindow,
        to contentSize: CGSize,
        animated: Bool
    ) {
        let currentFrame = window.frame
        let targetFrameSize = window.frameRect(forContentRect: NSRect(origin: .zero, size: contentSize)).size
        guard abs(currentFrame.width - targetFrameSize.width) > 0.5
            || abs(currentFrame.height - targetFrameSize.height) > 0.5 else {
            return
        }
        var nextFrame = NSRect(
            x: currentFrame.midX - targetFrameSize.width * 0.5,
            y: currentFrame.maxY - targetFrameSize.height,
            width: targetFrameSize.width,
            height: targetFrameSize.height
        )
        if let visible = (window.screen ?? NSScreen.main)?.visibleFrame {
            nextFrame.origin.x = min(max(visible.minX + 8, nextFrame.origin.x), visible.maxX - nextFrame.width - 8)
            nextFrame.origin.y = min(max(visible.minY + 8, nextFrame.origin.y), visible.maxY - nextFrame.height - 8)
        }
        window.setFrame(nextFrame, display: true, animate: animated)
        window.invalidateShadow()
    }

    @MainActor
    private static var activePreferencesHeightWindows: [ObjectIdentifier: Int] = [:]

    private final class NotificationObserverHolder: NSObject {
        private var tokens: [NSObjectProtocol]

        init(tokens: [NSObjectProtocol]) {
            self.tokens = tokens
        }

        deinit {
            let nc = NotificationCenter.default
            for token in tokens {
                nc.removeObserver(token)
            }
        }
    }

    private nonisolated(unsafe) static var preferencesObserversKey: UInt8 = 0

    @MainActor
    package static func makePreferencesWindow(
        viewModel: CloudTuneViewModel,
        onClose: (() -> Void)? = nil,
        delegate: NSWindowDelegate? = nil
    ) -> NSWindow {
        let prefsView = MacPreferencesView(viewModel: viewModel, onClose: onClose)
        let hosting = NSHostingController(rootView: prefsView.frame(width: preferencesWindowWidth))
        hosting.sizingOptions = [.preferredContentSize]
        let window = NSWindow(contentViewController: hosting)
        window.identifier = NSUserInterfaceItemIdentifier("cloudtune.preferences")
        window.title = "偏好设置"
        window.styleMask = [.titled, .closable]
        window.isReleasedWhenClosed = false
        window.delegate = delegate
        window.appearance = resolvedAppearance(for: viewModel.appearancePreference)
        syncPreferencesWindowHeight(window)
        startObservingPreferencesWindowHeight(window: window, viewModel: viewModel)
        let willCloseToken = NotificationCenter.default.addObserver(
            forName: NSWindow.willCloseNotification,
            object: window,
            queue: .main
        ) { [weak window] _ in
            MainActor.assumeIsolated {
                guard let window else { return }
                stopObservingPreferencesWindowHeight(window: window)
            }
        }
        let didBecomeKeyToken = NotificationCenter.default.addObserver(
            forName: NSWindow.didBecomeKeyNotification,
            object: window,
            queue: .main
        ) { [weak window, weak viewModel] _ in
            MainActor.assumeIsolated {
                guard let window, let viewModel else { return }
                syncPreferencesWindowHeight(window)
                startObservingPreferencesWindowHeight(window: window, viewModel: viewModel)
            }
        }
        let holder = NotificationObserverHolder(tokens: [willCloseToken, didBecomeKeyToken])
        objc_setAssociatedObject(window, &preferencesObserversKey, holder, .OBJC_ASSOCIATION_RETAIN_NONATOMIC)
        return window
    }

    @MainActor
    package static func syncPreferencesWindowHeight(
        _ window: NSWindow,
        width: CGFloat = preferencesWindowWidth,
        minHeight: CGFloat = preferencesWindowMinHeight
    ) {
        guard let contentView = window.contentView else { return }
        contentView.layoutSubtreeIfNeeded()
        let fitted = contentView.fittingSize
        let targetContentSize = NSSize(width: width, height: max(minHeight, ceil(fitted.height)))
        let targetFrameSize = window.frameRect(forContentRect: NSRect(origin: .zero, size: targetContentSize)).size
        let currentFrame = window.frame
        guard abs(currentFrame.width - targetFrameSize.width) > 0.5
            || abs(currentFrame.height - targetFrameSize.height) > 0.5 else {
            return
        }
        var nextOrigin = NSPoint(
            x: currentFrame.origin.x,
            y: currentFrame.maxY - targetFrameSize.height
        )
        if let visible = (window.screen ?? NSScreen.main)?.visibleFrame,
           nextOrigin.y < visible.minY + 8 {
            nextOrigin.y = min(visible.maxY - targetFrameSize.height - 8, visible.minY + 8)
        }
        window.setFrame(NSRect(origin: nextOrigin, size: targetFrameSize), display: true, animate: false)
    }

    @MainActor
    private static func startObservingPreferencesWindowHeight(
        window: NSWindow,
        viewModel: CloudTuneViewModel
    ) {
        let id = ObjectIdentifier(window)
        let nextToken = (activePreferencesHeightWindows[id] ?? 0) &+ 1
        activePreferencesHeightWindows[id] = nextToken
        observePreferencesWindowHeight(window: window, viewModel: viewModel, token: nextToken)
    }

    @MainActor
    private static func stopObservingPreferencesWindowHeight(window: NSWindow) {
        activePreferencesHeightWindows.removeValue(forKey: ObjectIdentifier(window))
    }

    @MainActor
    private static func observePreferencesWindowHeight(
        window: NSWindow,
        viewModel: CloudTuneViewModel,
        token: Int
    ) {
        let id = ObjectIdentifier(window)
        guard activePreferencesHeightWindows[id] == token else { return }
        withObservationTracking {
            _ = viewModel.settingsValidationError
            _ = viewModel.hasUnsavedSettingsDrafts
            _ = viewModel.isAuthenticated
            _ = viewModel.accountName
            _ = viewModel.committedSettings.exportFolderDisplayName
            _ = viewModel.committedSettings.musicFolder?.name
        } onChange: { [weak window, weak viewModel] in
            Task { @MainActor [weak window, weak viewModel] in
                guard let window, let viewModel else { return }
                guard activePreferencesHeightWindows[ObjectIdentifier(window)] == token else { return }
                observePreferencesWindowHeight(window: window, viewModel: viewModel, token: token)
                syncPreferencesWindowHeight(window)
                // Re-sync after SwiftUI completes its layout pass for inserted/removed error banners.
                await Task.yield()
                guard activePreferencesHeightWindows[ObjectIdentifier(window)] == token else { return }
                syncPreferencesWindowHeight(window)
            }
        }
    }
}
#endif

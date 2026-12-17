/**
 * ScintillaView for iOS (MAC-100): Scintilla hosted in UIKit, behind the same Objective-C API as the
 * Cocoa backend's ScintillaView (message:wParam:lParam:, a delegate receiving SCNotification), so
 * Inkpad's shared Swift code (ScintillaView+Messages, EditorStyler, search, marking) runs unchanged.
 *
 * Scintilla has no iOS backend of its own. The drawing (Core Graphics + Core Text) is Scintilla's
 * Cocoa SurfaceImpl, compiled for iOS by scripts/build-deps-ios.sh; this view, ScintillaIOS.mm and
 * PlatIOS.mm are the UIKit half. Scintilla scrolls itself (top line + horizontal offset, as on GTK);
 * a UIScrollView only supplies the gestures, inertia and indicators.
 *
 * Copyright 2026 Shmilovitz. Derived from Scintilla's Cocoa backend (Mike Lischke, Sun Microsystems,
 * Oracle; dual licensed under LGPL v2.1 and the Scintilla license) — see License.txt in vendor.
 */
#import <UIKit/UIKit.h>
#import "Scintilla.h"

NS_ASSUME_NONNULL_BEGIN

/// The receiver of Scintilla's notifications (SCN_*), as in the Cocoa backend.
@protocol ScintillaNotificationProtocol
- (void) notification: (SCNotification *) notification;
@end

@interface ScintillaView : UIView <UIKeyInput, UITextInputTraits, UIScrollViewDelegate, UIEditMenuInteractionDelegate>

@property(nonatomic, weak, nullable) id<ScintillaNotificationProtocol> delegate;

/// Sends a message to Scintilla, as SendMessage would on Windows.
- (sptr_t) message: (unsigned int) message wParam: (uptr_t) wParam lParam: (sptr_t) lParam;
/// `name` if iOS has that font family, else Menlo (SCI_STYLESETFONT goes through this).
+ (NSString *) availableFontFamily: (NSString *) name;

/// The whole text as UTF-8 (the documents are always UTF-8 inside Scintilla).
@property(nonatomic, copy) NSString *string;

/// Whether typing reaches the document (SCI_SETREADONLY's inverse).
@property(nonatomic, getter=isEditable) BOOL editable;

/// Whether becoming first responder brings up the software keyboard (default YES). A read-only
/// pane such as Search results sets NO: it still takes focus, so hardware keys reach it.
@property(nonatomic) BOOL showsKeyboard;

/// Shows the keyboard: the editor becomes first responder.
- (void) focus;

/// Shows the edit menu (Cut, Copy, Paste, Select All…) at a point of the view.
- (void) showEditMenuAt: (CGPoint) point;

/// The view Scintilla draws into (it stays over the visible area while the scroll view moves).
@property(nonatomic, readonly) UIView *contentView;
@property(nonatomic, readonly) UIScrollView *scrollView;

@end

NS_ASSUME_NONNULL_END

// Stands in for <Cocoa/Cocoa.h> in the generated copies of Scintilla's Cocoa drawing code
// (scripts/build-deps-ios.sh, MAC-100): UIKit, plus the AppKit geometry names that code uses,
// mapped to Core Graphics (on the Mac, NSRect is CGRect too).
#ifndef IOS_COCOA_SHIM_H
#define IOS_COCOA_SHIM_H

#import <UIKit/UIKit.h>
#import <CoreText/CoreText.h>

typedef CGRect NSRect;
typedef CGPoint NSPoint;
typedef CGSize NSSize;

#define NSMakeRect CGRectMake
#define NSMakePoint CGPointMake
#define NSMakeSize CGSizeMake
#define NSMinX CGRectGetMinX
#define NSMinY CGRectGetMinY
#define NSMaxX CGRectGetMaxX
#define NSMaxY CGRectGetMaxY
#define NSMidX CGRectGetMidX
#define NSMidY CGRectGetMidY
#define NSWidth CGRectGetWidth
#define NSHeight CGRectGetHeight
#define NSZeroRect CGRectZero
#define NSZeroSize CGSizeZero
#define NSZeroPoint CGPointZero
#define NSIntersectsRect CGRectIntersectsRect
#define NSPointInRect(p, r) CGRectContainsPoint(r, p)

#endif

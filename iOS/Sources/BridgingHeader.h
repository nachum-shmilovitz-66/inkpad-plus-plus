// Exposes Scintilla's UIKit view (iOS/Engine) and the Lexilla, uchardet and Boost regex C APIs to
// Swift. The libraries and headers come from build/ios-deps (scripts/build-deps-ios.sh).

#import "ScintillaView.h"
#import "Scintilla.h"
#import "SciLexer.h"
#import "Lexilla.h"
#import "uchardet.h"
#import "BoostRegexSearch.h"

// scripts/deps/BoostRegexLocale.cxx: the last Boost regex error message.
const char *InkpadRegexErrorMessage(void);

#include <stdint.h>
#include <gtk/gtk.h>
#include "Sci_Position.h"
#include "Scintilla.h"
#include "ScintillaWidget.h"
#include "SciLexer.h"
#include "Lexilla.h"
#include "uchardet.h"
#include "BoostRegexSearch.h"
// upstream Boost engine: the text of the last invalid regex error (scripts/deps/BoostRegexLocale.cxx).
const char *InkpadRegexErrorMessage(void);

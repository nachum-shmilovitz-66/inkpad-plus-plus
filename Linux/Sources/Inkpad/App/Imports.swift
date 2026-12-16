// Module-wide imports for the Linux build (MAC-91): every file of the `Inkpad` module, the shared
// Mac sources included, sees Foundation's XML classes, GTK and Scintilla without importing them.
@_exported import Foundation
#if canImport(FoundationXML)
@_exported import FoundationXML
#endif
#if canImport(FoundationNetworking)
@_exported import FoundationNetworking
#endif
@_exported import CGtk
@_exported import CScintilla

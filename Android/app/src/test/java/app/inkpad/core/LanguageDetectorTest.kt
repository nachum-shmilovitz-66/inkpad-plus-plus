package app.inkpad.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** First-line detection, as upstream's detectLanguageFromTextBeginning. */
class LanguageDetectorTest {
    private fun detect(text: String) = LanguageDetector.fromTextBeginning(text.toByteArray())

    @Test
    fun shebangs() {
        assertEquals("bash", detect("#!/bin/bash\necho"))
        assertEquals("python", detect("#!/usr/bin/python3\n"))
        assertEquals("perl", detect("#!/usr/bin/env perl\n"))
        assertEquals("javascript.js", detect("#!/usr/bin/env node\n"))
        assertEquals("ruby", detect("#!/usr/bin/ruby\n"))
        assertEquals("bash", detect("#!/usr/bin/zsh -f\n"))
        assertNull(detect("#!/usr/bin/awk -f\n"))
    }

    @Test
    fun markupPrefixes() {
        assertEquals("xml", detect("<?xml version=\"1.0\"?>"))
        assertEquals("php", detect("<?php echo 1;"))
        assertEquals("html", detect("<html><body>"))
        assertEquals("html", detect("<!DOCTYPE html>"))
        assertNull(detect("<!doctype html>"))
        assertEquals("php", detect("<? short tag"))
        assertNull(detect("@echo off\r\n"))
    }

    @Test
    fun bomBlankLinesAndLimits() {
        assertEquals("xml", LanguageDetector.fromTextBeginning(bytes(0xEF, 0xBB, 0xBF) + "<?xml ?>".toByteArray()))
        assertEquals("xml", detect("\n\n  \t<?xml ?>"))
        assertNull(detect("<?x"))
        assertNull(detect("    "))
        assertNull(detect("#!" + "x".repeat(40) + "python"))
        assertNull(detect("#!/bin/env\npython"))
    }

    @Test
    fun specialFileNames() {
        assertEquals("python", LanguageDetector.fileNames["sconstruct"])
        assertEquals("bash", LanguageDetector.fileNames["pkgbuild"])
        assertEquals("ruby", LanguageDetector.fileNames["vagrantfile"])
    }
}

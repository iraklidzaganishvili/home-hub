package com.ikohub

import org.junit.Assert.*
import org.junit.Test

class BrowseApiTest {
    private val api = HubApi(HubConfig("https://hub.example/", "http://100.64.0.20:8791", "test-token"))

    @Test fun windowsPathTravelsAsOneEncodedQueryParameter() {
        val path = """C:\Users\User\Pictures\café & 100% #1.jpg"""
        val request = api.browse("file", path).build()
        assertEquals("/api/browse/file", request.url.encodedPath)
        assertEquals(path, request.url.queryParameter("path"))
        assertEquals(listOf("api", "browse", "file"), request.url.pathSegments)
        assertFalse(request.url.encodedQuery!!.contains('#'))
        assertEquals("Bearer test-token", request.header("Authorization"))
        val search = api.browse("search", """C:\""", mapOf("q" to "a b", "limit" to "50")).build()
        assertEquals("""C:\""", search.url.queryParameter("path"))
        assertEquals("a b", search.url.queryParameter("q"))
        assertNull(api.browse("roots").build().url.queryParameter("path"))
    }

    @Test fun rootsKeepDrivesAndDropInvalidPaths() {
        val roots = parseRoots("""[
            {"name":"Desktop","path":"C:\\Users\\x\\Desktop","kind":"folder"},
            {"name":"Local disk (C:)","path":"C:\\","kind":"drive","free":487527243776,"total":999507046400},
            {"name":"Dup","path":"C:\\","kind":"drive"},
            {"name":"Bad","path":"C:\\a\nb"},
            {"name":"NoPath"}
        ]""")
        assertEquals(listOf("Desktop", "Local disk (C:)"), roots.map { it.name })
        assertFalse(roots[0].drive)
        assertTrue(roots[1].drive)
        assertEquals(487527243776L, roots[1].free)
        assertNull(roots[0].total)
    }

    @Test fun listingParsesEntriesCrumbsAndRejectsUnsafeNames() {
        val listing = parseListing("""{
            "path":"C:\\Users\\x\\Pictures\\Trip",
            "crumbs":[{"name":"Pictures","path":"C:\\Users\\x\\Pictures"},{"name":"Trip","path":"C:\\Users\\x\\Pictures\\Trip"}],
            "entries":[
                {"name":"Day 1","path":"C:\\Users\\x\\Pictures\\Trip\\Day 1","size":0,"mtime":1763314252000,"is_dir":true,"kind":"dir","thumb":true},
                {"name":"big.jpg","path":"C:\\Users\\x\\Pictures\\Trip\\big.jpg","size":5780559,"mtime":1763314252000,"is_dir":false,"kind":"image","thumb":true},
                {"name":"..","path":"C:\\Users\\x","is_dir":true},
                {"name":"a\\b","path":"C:\\a\\b"},
                {"name":"nopath.txt"},
                {"name":"neg.bin","path":"C:\\neg.bin","size":-5,"mtime":0,"future":1}
            ],
            "truncated":true
        }""")
        assertEquals("C:\\Users\\x\\Pictures\\Trip", listing.path)
        assertEquals(listOf("Pictures", "Trip"), listing.crumbs.map { it.name })
        assertEquals(listOf("Day 1", "big.jpg", "neg.bin"), listing.entries.map { it.name })
        assertTrue(listing.entries[0].isDir)
        assertFalse("folders never get thumbnails", listing.entries[0].thumb)
        assertTrue(listing.entries[1].thumb)
        assertEquals(5780559L, listing.entries[1].size)
        assertEquals(1763314252000L, listing.entries[1].modified)
        assertEquals(0L, listing.entries[2].size)
        assertNull(listing.entries[2].modified)
        assertEquals("file", listing.entries[2].kind)
        assertTrue(listing.truncated)
    }

    @Test fun listingWithoutPathIsAnError() {
        assertThrows(java.io.IOException::class.java) { parseListing("""{"entries":[]}""") }
    }

    @Test fun searchResultsAreDeduplicated() {
        val result = parseSearch("""{"entries":[
            {"name":"a.txt","path":"C:\\a.txt","size":1,"is_dir":false},
            {"name":"a.txt","path":"C:\\a.txt","size":1,"is_dir":false},
            {"name":"b","path":"C:\\b","is_dir":true}
        ],"truncated":false}""")
        assertEquals(2, result.entries.size)
        assertFalse(result.truncated)
        assertEquals("dir", result.entries[1].kind)
    }

    @Test fun junctionListingIsShownForTheRequestedPathNotTheResolvedOne() {
        val requested = """C:\Users\x\Desktop\Link"""
        val resolved = parseListing("""{"path":"D:\\Data","crumbs":[{"name":"Local disk (D:)","path":"D:\\"},
            {"name":"Data","path":"D:\\Data"}],"entries":[],"truncated":false}""")
        val files = com.ikohub.files.MachineFiles(HubConfig("https://hub.example/", "http://100.64.0.20:8791", "t"), com.ikohub.files.FileMachine.Pc)
        val browser = com.ikohub.files.FilesBrowser(files, com.ikohub.files.FilesLook())
        browser.open(requested)
        browser.folders[requested] = browser.folder(resolved.entries, resolved.crumbs, resolved.truncated)
        assertEquals(listOf("Local disk (D:)", "Data"), browser.crumbs(requested).map { it.name })
        browser.up()
        assertEquals("""D:\""", browser.location)
    }

    @Test fun httpErrorsGetFriendlyMessages() {
        assertEquals("Access denied. Check the API token.", httpErrorMessage(401, """{"error":"unauthorized"}"""))
        assertEquals("That item isn't shared with the phone.",
            httpErrorMessage(403, """{"error":"outside the shared folders"}"""))
        assertEquals("Access to this item was denied.", httpErrorMessage(403, """{"error":"file access denied"}"""))
        assertEquals("Access to this item was denied.", httpErrorMessage(403, null))
        assertEquals("The file is in use by another program.",
            httpErrorMessage(409, """{"error":"file is in use by another program"}"""))
        assertEquals("A stream is already connected.", httpErrorMessage(409, """{"error":"a stream is already connected"}"""))
        assertEquals("The PC is busy with another request.", httpErrorMessage(409, "<html>"))
        assertEquals("The PC refused the request: invalid path.", httpErrorMessage(400, """{"error":"invalid path"}"""))
        assertEquals(SERVER_PROBLEM, httpErrorMessage(500, """{"error":"file operation failed"}"""))
    }
}

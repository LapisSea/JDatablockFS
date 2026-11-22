package com.lapissea.dfs.inspect.display.imgui;

import com.lapissea.dfs.inspect.display.imgui.components.TracePanel;
import org.testng.annotations.Test;

import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class TracePanelTest{

	private static final String WRITE_EVENT = String.join(
		"\n",
		"java.lang.Throwable: writeEvent",
		"    at JDatablockFS.tools@1.0/com.lapissea.dfs.inspect.DBLogConnection$Snapshot.capture(DBLogConnection.java:36)",
		"    at JDatablockFS.tools@1.0/com.lapissea.dfs.inspect.DBLogConnection$OfRemote$IPCSession.writeEvent(DBLogConnection.java:209)",
		"    at JDatablockFS.core/com.lapissea.dfs.io.impl.CursorIOData.logWriteEvent(CursorIOData.java:465)",
		"    at JDatablockFS.core/com.lapissea.dfs.io.impl.CursorIOData$CursorRandomIO.writeAtOffsets(CursorIOData.java:291)",
		"    at JDatablockFS.core/com.lapissea.dfs.io.IOTransactionBuffer$TransactionExport.apply(IOTransactionBuffer.java:40)",
		"    at JDatablockFS.core/com.lapissea.dfs.io.RandomIO$Creator.io(RandomIO.java:136)",
		"    at JDatablockFS.core/com.lapissea.dfs.io.IOInterface.applyTransaction(IOInterface.java:134)",
		"    at JDatablockFS.core/com.lapissea.dfs.io.IOTransactionState$Scope.close(IOTransactionState.java:76)",
		"    at JDatablockFS.core/com.lapissea.dfs.objects.collections.HashIOMap.putToSet(HashIOMap.java:255)",
		"    at JDatablockFS.core/com.lapissea.dfs.objects.collections.HashIOMap.put(HashIOMap.java:499)",
		"    at JDatablockFS.tools@1.0/com.lapissea.dfs.inspect.LogServerDummyData.mapAdd(LogServerDummyData.java:45)",
		"    at java.base/java.lang.Thread.run(Thread.java:1474)");

	@Test
	public void filteringKeepsCausesAndTransactionBoundaries(){
		String trace    = "Failure mentioning .impl.\r\n\tat pkg.impl.Reader.read(Reader.java:1)\r\n\tat pkg.impl.Writer.write(Writer.java:2)\r\nCaused by: broken\r\n\tat pkg.impl.Transaction.commit(Transaction.java:3)\r\nSuppressed: another\r\n\tat pkg.impl.Hidden.last(Hidden.java:4)";
		var    filtered = TracePanel.lines(trace, true);
		assertEquals(filtered.size(), 6);
		assertEquals(filtered.get(1), "\t... 2 implementation frames hidden");
		assertTrue(filtered.get(3).contains("Transaction.commit"));
		assertEquals(filtered.getLast(), "\t... 1 implementation frame hidden");
		assertEquals(TracePanel.lines(trace, false).size(), 7);
	}

	@Test
	public void writeEventsStartAtTheOutermostIOCall(){
		var filtered = TracePanel.lines(WRITE_EVENT, true);
		assertEquals(filtered.get(0), "java.lang.Throwable: writeEvent");
		assertEquals(filtered.get(1), "\t... 7 write delivery frames hidden");
		assertTrue(filtered.get(2).contains("IOTransactionState$Scope.close"));
		assertTrue(filtered.get(3).contains("HashIOMap.putToSet"));
		assertTrue(filtered.getLast().contains("Thread.run"), "The caller side, including tools frames, is untouched");
		assertEquals(filtered.size(), 7);
		assertEquals(TracePanel.lines(WRITE_EVENT, false).size(), 13);
	}

	@Test
	public void failuresKeepTheirTopFrames(){
		var failure  = WRITE_EVENT.replace("writeEvent", "Bad data");
		var filtered = TracePanel.lines(failure, true);
		assertTrue(filtered.get(1).contains("DBLogConnection$Snapshot.capture"), "Only write events are trimmed from the top");
	}

	@Test
	public void framesAreSplitIntoColoredParts(){
		var line  = "    at JDatablockFS.core/com.lapissea.dfs.io.IOInterface.applyTransaction(IOInterface.java:134)";
		var segs  = TracePanel.segments(line);
		var texts = segs.stream().map(TracePanel.Segment::text).toList();
		assertEquals(String.join("", texts), line);
		assertEquals(texts.subList(0, 2), List.of("    at ", "JDatablockFS.core/"));
		assertEquals(texts.subList(texts.size() - 4, texts.size()), List.of("applyTransaction", "(", "IOInterface.java:134", ")"));
		var dots = segs.stream().filter(s -> s.text().equals(".")).toList();
		assertEquals(dots.size(), 5);
		dots.forEach(d -> assertNotNull(d.color()));
		assertNull(segs.stream().filter(s -> s.text().equals("IOInterface")).findFirst().orElseThrow().color());

		assertEquals(TracePanel.segments("\tat Foo.bar(Native Method)").getLast().text(), ")");
		assertEquals(TracePanel.segments("Caused by: x").size(), 1);
		assertEquals(TracePanel.segments("").size(), 0);
	}
	
	@Test
	public void framesExposeCopyableParts(){
		var frame = TracePanel.frame("    at JDatablockFS.core/com.lapissea.dfs.io.IOTransactionState$Scope.close(IOTransactionState.java:76)");
		assertEquals(frame.className(), "com.lapissea.dfs.io.IOTransactionState$Scope");
		assertEquals(frame.simpleClassName(), "IOTransactionState");
		assertEquals(frame.qualifiedMethod(), "com.lapissea.dfs.io.IOTransactionState$Scope.close");
		assertEquals(frame.location(), "IOTransactionState.java:76");
		assertNull(TracePanel.frame("    at Foo.bar").location());
		assertNull(TracePanel.frame("Caused by: x"));
	}
}

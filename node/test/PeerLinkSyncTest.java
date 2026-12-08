package node.test;

import com.google.protobuf.ByteString;
import duckutil.ConfigMem;
import io.grpc.stub.StreamObserver;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import snowblossom.lib.ChainHash;
import snowblossom.lib.Globals;
import snowblossom.node.PeerLink;
import snowblossom.node.SnowBlossomNode;
import snowblossom.proto.BlockHeader;
import snowblossom.proto.BlockPreview;
import snowblossom.proto.BlockSummary;
import snowblossom.proto.PeerMessage;
import snowblossom.proto.PreviewChain;

public class PeerLinkSyncTest
{
  @Rule
  public TemporaryFolder test_folder = new TemporaryFolder();

  @BeforeClass
  public static void loadProvider()
  {
    Globals.addCryptoProvider();
  }

  private SnowBlossomNode startTestNode()
    throws Exception
  {
    TreeMap<String, String> cfg = new TreeMap<>();
    cfg.put("db_type", "atomic_file");
    cfg.put("db_path", test_folder.newFolder().getPath());
    cfg.put("network", "regshard");
    return new SnowBlossomNode(new ConfigMem(cfg));
  }

  private static class RecordingSink implements StreamObserver<PeerMessage>
  {
    final List<PeerMessage> messages = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void onNext(PeerMessage value)
    {
      messages.add(value);
    }

    @Override
    public void onError(Throwable t) {}

    @Override
    public void onCompleted() {}

    Set<ChainHash> getRequestedBlocks()
    {
      HashSet<ChainHash> set = new HashSet<>();
      synchronized(messages)
      {
        for(PeerMessage m : messages)
        {
          if (m.hasReqBlock())
          {
            set.add(new ChainHash(m.getReqBlock().getBlockHash()));
          }
        }
      }
      return set;
    }

    void clear()
    {
      messages.clear();
    }
  }

  private static BlockSummary makeSummary(int shard, int height, ChainHash hash, ChainHash prev)
  {
    BlockHeader header = BlockHeader.newBuilder()
      .setShardId(shard)
      .setBlockHeight(height)
      .setSnowHash(hash.getBytes())
      .setPrevBlockHash(prev.getBytes())
      .build();
    return BlockSummary.newBuilder()
      .setHeader(header)
      .build();
  }

  private static BlockPreview makePreview(int shard, int height, ChainHash hash, ChainHash prev)
  {
    return BlockPreview.newBuilder()
      .setShardId(shard)
      .setBlockHeight(height)
      .setSnowHash(hash.getBytes())
      .setPrevBlockHash(prev.getBytes())
      .build();
  }

  @Test
  public void testCrossLinkShardSplitNotification()
    throws Exception
  {
    SnowBlossomNode node = startTestNode();
    try
    {
      ChainHash b10 = ChainHash.getRandom();
      ChainHash b11 = ChainHash.getRandom();
      ChainHash s1_12 = ChainHash.getRandom();
      ChainHash s2_12 = ChainHash.getRandom();

      // Put b10 in DB as the current known block
      node.getDB().getBlockSummaryMap().put(b10.getBytes(), makeSummary(0, 10, b10, ChainHash.ZERO_HASH));

      RecordingSink sinkA = new RecordingSink();
      RecordingSink sinkB = new RecordingSink();
      PeerLink linkA = new PeerLink(node, sinkA);
      PeerLink linkB = new PeerLink(node, sinkB);
      node.getPeerage().register(linkA);
      node.getPeerage().register(linkB);
      sinkA.clear();
      sinkB.clear();

      // Link A sees b11 first and wins reserveBlock(b11)
      linkA.onNext(PeerMessage.newBuilder()
        .setPreviewChain(PreviewChain.newBuilder()
          .addPreviews(makePreview(0, 11, b11, b10))
          .build())
        .build());
      Assert.assertTrue(sinkA.getRequestedBlocks().contains(b11));

      // Link B sees b11 AND both split child shards s1_12 and s2_12
      linkB.onNext(PeerMessage.newBuilder()
        .setPreviewChain(PreviewChain.newBuilder()
          .addPreviews(makePreview(0, 11, b11, b10))
          .addPreviews(makePreview(1, 12, s1_12, b11))
          .addPreviews(makePreview(2, 12, s2_12, b11))
          .build())
        .build());

      // Link B should NOT have requested b11 (already reserved by Link A) or child shards yet
      Assert.assertFalse(sinkB.getRequestedBlocks().contains(b11));
      Assert.assertFalse(sinkB.getRequestedBlocks().contains(s1_12));
      Assert.assertFalse(sinkB.getRequestedBlocks().contains(s2_12));

      // Simulate b11 being ingested (e.g. via Link A) and broadcast to Peerage
      node.getDB().getBlockSummaryMap().put(b11.getBytes(), makeSummary(0, 11, b11, b10));
      node.getPeerage().notifyBlockIngested(b11, b10);

      // Link B must immediately request BOTH split child shards s1_12 and s2_12
      Set<ChainHash> reqB = sinkB.getRequestedBlocks();
      Assert.assertTrue("Expected linkB to request shard 1 child", reqB.contains(s1_12));
      Assert.assertTrue("Expected linkB to request shard 2 child", reqB.contains(s2_12));
    }
    finally
    {
      node.stop();
    }
  }

  @Test
  public void testAlreadyIngestedChainDrainsToSplitFrontier()
    throws Exception
  {
    SnowBlossomNode node = startTestNode();
    try
    {
      ChainHash b10 = ChainHash.getRandom();
      ChainHash b11 = ChainHash.getRandom();
      ChainHash b12 = ChainHash.getRandom();
      ChainHash b13 = ChainHash.getRandom();
      ChainHash s1_14 = ChainHash.getRandom();
      ChainHash s2_14 = ChainHash.getRandom();

      node.getDB().getBlockSummaryMap().put(b10.getBytes(), makeSummary(0, 10, b10, ChainHash.ZERO_HASH));

      // Reserve b11 externally (simulating another link that reserved it)
      Assert.assertTrue(node.getBlockIngestor(0).reserveBlock(b11));

      RecordingSink sinkB = new RecordingSink();
      PeerLink linkB = new PeerLink(node, sinkB);

      // Link B receives previews b11..b13 and split children s1_14, s2_14
      linkB.onNext(PeerMessage.newBuilder()
        .setPreviewChain(PreviewChain.newBuilder()
          .addPreviews(makePreview(0, 11, b11, b10))
          .addPreviews(makePreview(0, 12, b12, b11))
          .addPreviews(makePreview(0, 13, b13, b12))
          .addPreviews(makePreview(1, 14, s1_14, b13))
          .addPreviews(makePreview(2, 14, s2_14, b13))
          .build())
        .build());

      // Nothing requested on Link B because b11 was already reserved
      Assert.assertTrue(sinkB.getRequestedBlocks().isEmpty());

      // Now b11, b12, b13 are ingested into DB without linkB receiving Block messages
      node.getDB().getBlockSummaryMap().put(b11.getBytes(), makeSummary(0, 11, b11, b10));
      node.getDB().getBlockSummaryMap().put(b12.getBytes(), makeSummary(0, 12, b12, b11));
      node.getDB().getBlockSummaryMap().put(b13.getBytes(), makeSummary(0, 13, b13, b12));

      // Periodic scanReadyBlocks() must walk past b11..b13 and request both split children
      linkB.scanReadyBlocks();

      Set<ChainHash> reqB = sinkB.getRequestedBlocks();
      Assert.assertFalse(reqB.contains(b11));
      Assert.assertFalse(reqB.contains(b12));
      Assert.assertFalse(reqB.contains(b13));
      Assert.assertTrue("Expected linkB to request shard 1 child", reqB.contains(s1_14));
      Assert.assertTrue("Expected linkB to request shard 2 child", reqB.contains(s2_14));
    }
    finally
    {
      node.stop();
    }
  }

  @Test
  public void testReserveContentionFailoverAfterExpiry()
    throws Exception
  {
    SnowBlossomNode node = startTestNode();
    try
    {
      ChainHash b10 = ChainHash.getRandom();
      ChainHash b11 = ChainHash.getRandom();
      ChainHash b12 = ChainHash.getRandom();

      node.getDB().getBlockSummaryMap().put(b10.getBytes(), makeSummary(0, 10, b10, ChainHash.ZERO_HASH));

      RecordingSink sinkA = new RecordingSink();
      RecordingSink sinkB = new RecordingSink();
      PeerLink linkA = new PeerLink(node, sinkA);
      PeerLink linkB = new PeerLink(node, sinkB);

      PreviewChain chain = PreviewChain.newBuilder()
        .addPreviews(makePreview(0, 11, b11, b10))
        .addPreviews(makePreview(0, 12, b12, b11))
        .build();

      // Link A reserves b11 and then closes before delivering it
      linkA.onNext(PeerMessage.newBuilder().setPreviewChain(chain).build());
      Assert.assertTrue(sinkA.getRequestedBlocks().contains(b11));

      // Link B loses reserveBlock(b11)
      linkB.onNext(PeerMessage.newBuilder().setPreviewChain(chain).build());
      Assert.assertFalse(sinkB.getRequestedBlocks().contains(b11));

      linkA.close();

      // Wait for the 15s reserveBlock TTL to expire, then scanReadyBlocks() on Link B
      Thread.sleep(15200);
      linkB.scanReadyBlocks();

      Assert.assertTrue("Expected linkB to recover and request b11 after linkA closed",
        sinkB.getRequestedBlocks().contains(b11));
    }
    finally
    {
      node.stop();
    }
  }

  @Test
  public void testInFlightBlockSuppressesDuplicateReserve()
    throws Exception
  {
    SnowBlossomNode node = startTestNode();
    try
    {
      ChainHash h = ChainHash.getRandom();
      Assert.assertTrue(node.getBlockIngestor(0).claimBlockIngest(h));
      Assert.assertFalse(node.getBlockIngestor(0).claimBlockIngest(h));
      Assert.assertFalse(node.getBlockIngestor(0).reserveBlock(h));

      node.getBlockIngestor(0).releaseBlockIngest(h);
      Assert.assertTrue(node.getBlockIngestor(0).reserveBlock(h));
    }
    finally
    {
      node.stop();
    }
  }
}

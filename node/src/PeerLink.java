package snowblossom.node;

import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.SetMultimap;
import com.google.common.collect.ListMultimap;
import duckutil.MetricLog;
import io.grpc.ManagedChannel;
import io.grpc.stub.StreamObserver;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import snowblossom.lib.*;
import snowblossom.lib.tls.MsgSigUtil;
import snowblossom.proto.*;

/**
 * This class exists to present a single view of a peer regardless
 * of if we are the client or server.  We don't really care.
 * Messages to the other side go out on the 'sink'.
 * Messages come in on the onNext() method.
 */
public class PeerLink implements StreamObserver<PeerMessage>
{
  private static final Logger logger = Logger.getLogger("snowblossom.peering");

  private SnowBlossomNode node;
  private StreamObserver<PeerMessage> sink;
  private ManagedChannel channel;
  private volatile boolean closed;

  private boolean server_side;
  private String link_id;
  private long last_received_message_time;
  private boolean got_first_tip = false;
  private PeerInfo peer_info; //set immediately when we are client, set eventually otherwise

  private static final long PREVIEW_RETRY_TIME = 60000L;

  private final Object plan_lock = new Object();

  // Set of hashes that we have some sort of a plan to get already
  private HashSet<ChainHash> plan_block_set = new HashSet<>();

  // Maps hash of a block to the set of blocks we want to download
  // once we have it
  private SetMultimap<ChainHash, ChainHash> desire_block_map =
                     MultimapBuilder.hashKeys().hashSetValues().build();

  // Parent hashes known to be in our DB (or ZERO_HASH for genesis) that still
  // have desired child blocks waiting to be downloaded
  private HashSet<ChainHash> frontier_parents = new HashSet<>();

  // Maps a missing parent hash to the last time we requested a PreviewChain for it
  private HashMap<ChainHash, Long> pending_preview_map = new HashMap<>();

  public PeerLink(SnowBlossomNode node, StreamObserver<PeerMessage> sink)
  {
    this.node = node;
    this.sink = sink;
    server_side=true;
    setLinkId();
    last_received_message_time = System.currentTimeMillis();

  }

  public PeerLink(SnowBlossomNode node, String link_id, PeerInfo info)
  {
    this.node = node;
    server_side=false;

    this.link_id = link_id;
    this.peer_info = info;
    last_received_message_time = System.currentTimeMillis();
  }

  private void setLinkId()
  {
    Random rnd = new Random();
    byte[] b=new byte[6];
    rnd.nextBytes(b);

    link_id = HexUtil.getHexString(b);

  }
  public void setSink(StreamObserver<PeerMessage> sink)
  {
    this.sink=sink;
  }
  public void setChannel(ManagedChannel channel)
  {
    this.channel = channel;
  }

  @Override
  public void onCompleted()
  {
    close();
  }

  @Override
  public void onError(Throwable t)
  {
    logger.log(Level.FINEST,"link error: " + t);
    close();
  }


  /**
   * This peer syncing is ever so much fun.  The basic contract is that each side sends its
   * PeerChainTip on connect, on each new block, and every 10 seconds.  Then the other side has to
   * ask if it is interested in anything.
   *
   * So when a side receives a tip, it decides if it wants what the peer is selling.
   */
  @Override
  public void onNext(PeerMessage msg)
  {

    last_received_message_time = System.currentTimeMillis();
    MetricLog mlog = new MetricLog();
    try
    {
      mlog.setOperation("peer_message");
      mlog.setModule("peer_link");
      mlog.set("peer", getLinkId());
      mlog.set("size", msg.toByteString().size());

      if (msg.hasTx())
      {
        Transaction tx = msg.getTx();
        mlog.set("type","tx");
        //logger.info("TX: " + new ChainHash(tx.getTxHash()));
        try
        {
          if (node.getMemPool().addTransaction(tx, true))
          {
            node.getTxBroadcaster().send(tx);
          }
          else
          {
            //logger.info("Chill false");
          }
        }
        catch(ValidationException e)
        {
          if (e.toString().contains("Unable to find source tx"))
          {
            if (node.areWeSynced())
            {
              ChainHash tx_id =  new ChainHash(tx.getTxHash());

              if (node.getBlockIngestor().reserveTxCluster(tx_id))
              {
                logger.fine("Requesting cluster for tx: " +  tx_id);
                writeMessage( PeerMessage.newBuilder()
                  .setReqCluster(
                    RequestTransaction.newBuilder().setTxHash(tx.getTxHash()).build())
                .build());
              }
            }
          }
        }
        // do not care about tx validation errors from peers
      }
      else if (msg.hasTip())
      {
        mlog.set("type","tip");
        PeerChainTip tip = msg.getTip();
        if (!node.getParams().getNetworkName().equals(tip.getNetworkName()))
        {
          logger.log(Level.FINE, String.format("Peer has wrong name: %s", tip.getNetworkName()));
          close();
          return;
        }
        node.getPeerage().reportTip();

        try(MetricLog mlog_sub = new MetricLog(mlog, "tip_trust"))
        {
          List<ChainHash> req_import_blocks = node.getShardUtxoImport().checkTipTrust(mlog_sub, msg.getTip());
          if (req_import_blocks != null)
          {
            for(ChainHash h : req_import_blocks)
            {
              logger.log(Level.FINE, "Requesting Import Block: " + h);
              writeMessage( PeerMessage.newBuilder().setReqImportBlock(
                RequestImportedBlock.newBuilder().setBlockHash(h.getBytes()).build())
                .build());
            }
            mlog.set("req_imp_block_count", req_import_blocks.size());
          }
        }
        checkTipForInterestThing(msg.getTip());


        // When we first get a tip from a node we connected to
        // update the peer info showing the success in getting a tip
        if ((!got_first_tip) && (peer_info != null))
        {
          logger.log(Level.FINE, "Saving last passed");
          got_first_tip=true;
          PeerInfo pi = PeerInfo.newBuilder().mergeFrom(peer_info).setLastPassed(System.currentTimeMillis()).build();
          node.getPeerage().learnPeer(pi);
        }


        BlockHeader header = tip.getHeader();
        if (header.getSnowHash().size() > 0)
        {
          Validation.checkBlockHeaderBasics(node.getParams(), header, false);
          mlog.set("head_hash", new ChainHash(header.getSnowHash()).toString());
          mlog.set("head_shard", header.getShardId());
          mlog.set("head_height", header.getBlockHeight());
          considerBlockHeader(header, header.getShardId());
          node.getPeerage().setHighestHeader(header);
        }

        // save first peer info as opposite side
        if (tip.getPeersCount() > 0)
        {
          peer_info = tip.getPeers(0); // first entry is host we are talking to

        }
        for(PeerInfo pi : tip.getPeersList())
        {
          if (PeerUtil.isSane(pi, node.getParams()))
          {
            node.getPeerage().learnPeer(pi);
          }
        }
      }
      else if (msg.hasReqBlock())
      {
        mlog.set("type","req_block");
        // Other side is asking for a block
        ChainHash hash = new ChainHash(msg.getReqBlock().getBlockHash());
        mlog.set("hash", hash.toString());
        logger.fine("Got block request: " + hash);
        Block blk = node.getDB().getBlockMap().get(hash.getBytes());
        if (blk != null)
        {
          writeMessage( PeerMessage.newBuilder().setBlock(blk).build() );
        }
      }
      else if (msg.hasBlock())
      {
        mlog.set("type","block");
        // Getting a block, we probably asked for it.  See if we can eat it.
        Block blk = msg.getBlock();
        ChainHash blk_hash = new ChainHash(blk.getHeader().getSnowHash());
        ChainHash prev_hash = new ChainHash(blk.getHeader().getPrevBlockHash());

        mlog.set("hash", blk_hash.toString());
        try
        {
          logger.fine(String.format("Got block shard:%d height:%d %s ",
            blk.getHeader().getShardId(),
            blk.getHeader().getBlockHeight(),
            blk_hash.toString() ));
          // will only open if we are actually interested in this shard
          node.openShard(blk.getHeader().getShardId());
          BlockIngestor ingestor = node.getBlockIngestor(blk.getHeader().getShardId());
          if (ingestor != null)
          {
            if (ingestor.ingestBlock(blk))
            { // BlockIngestor notifies all links via Peerage.notifyBlockIngested,
              // also ensure this link advances even if not registered in Peerage
              onBlockIngested(blk_hash, prev_hash);
            }
            else if (node.getForgeInfo().getSummary(blk_hash) != null)
            { // Already ingested via another link; still advance this link's frontier
              onBlockIngested(blk_hash, prev_hash);
            }
          }
        }
        catch(ValidationException ve)
        {
          logger.info(String.format("Got a block %s that didn't validate - closing link", blk_hash));
          close();
          throw(ve);
        }
      }
      else if (msg.hasReqHeader())
      {
        mlog.set("type","req_header");
        ChainHash hash;
        int shard = msg.getReqHeader().getShardId();
        mlog.set("shard", shard);

        if (msg.getReqHeader().getBlockHash().size() > 0)
        {
          hash = new ChainHash(msg.getReqHeader().getBlockHash());
        }
        else
        {
          // Peer is asking for a block header
          int height = msg.getReqHeader().getBlockHeight();
          mlog.set("height", height);
          hash = node.getDB().getBlockHashAtHeight(shard, height);
        }

        // Note: this could be returning headers in parent shards
        // since we are recording them all in the height map
        if (hash != null)
        {
          mlog.set("hash", hash.toString());
          BlockSummary summary = node.getDB().getBlockSummaryMap().get(hash.getBytes());
          if (summary == null)
          {
            mlog.set("missing_summary", 1);
          }
          else
          {
            writeMessage( PeerMessage.newBuilder().setHeader(summary.getHeader()).setReqHeaderShardId(shard).build() );
          }
        }
      }
      else if (msg.hasHeader())
      {
        mlog.set("type","header");
        // We got a header, probably one we asked for
        BlockHeader header = msg.getHeader();
        mlog.set("hash", new ChainHash(header.getSnowHash()).toString());
        Validation.checkBlockHeaderBasics(node.getParams(), header, false);
        mlog.set("head_hash", new ChainHash(header.getSnowHash()).toString());
        mlog.set("head_shard", header.getShardId());
        mlog.set("head_height", header.getBlockHeight());
        considerBlockHeader(header, msg.getReqHeaderShardId());
      }
      else if (msg.hasReqCluster())
      {
        mlog.set("type","req_cluster");

        ChainHash tx_id = new ChainHash(msg.getReqCluster().getTxHash());
        mlog.set("hash", tx_id.toString());
        sendCluster(tx_id);
      }
      else if (msg.hasReqImportBlock())
      {
        mlog.set("type", "req_import_block");
        ChainHash hash = new ChainHash(msg.getReqImportBlock().getBlockHash());
        mlog.set("hash", hash.toString());

        ImportedBlock b = node.getShardUtxoImport().getImportBlock(hash);
        if (b != null)
        {
          writeMessage( PeerMessage.newBuilder().setImportBlock(b).build() );
        }
      }
      else if (msg.hasImportBlock())
      {
        mlog.set("type", "import_block");

        BlockHeader header = msg.getImportBlock().getHeader();
        mlog.set("hash", new ChainHash(header.getSnowHash()).toString());
        mlog.set("shard_id", header.getShardId());
        mlog.set("height", header.getBlockHeight());

        node.getShardUtxoImport().addImportedBlock(msg.getImportBlock());
      }
      else if (msg.hasReqPreviewChain())
      {
        RequestPreviewChain req = msg.getReqPreviewChain();

        PreviewChain chain = node.getForgeInfo().getPreviewChain(
          new ChainHash(req.getStartBlockHash()), 
          req.getRequestedBlocksBack());
        writeMessage( PeerMessage.newBuilder().setPreviewChain(chain).build() );
      }
      else if (msg.hasPreviewChain())
      {
        PreviewChain pre_chain = msg.getPreviewChain();

        investigatePreviews( pre_chain.getPreviewsList() ); 
      }
    }
    catch(ValidationException e)
    {
      mlog.set("exception", e.toString());
      logger.log(Level.INFO, "Some validation error from " + getLinkId(), e);
    }
    catch(Throwable e)
    {
      mlog.set("exception", e.toString());
      logger.log(Level.INFO, "Some bs from " + getLinkId(), e);
      close();
    }
    finally
    {
      mlog.close();
    }
  }

  private void sendCluster(ChainHash tx_id)
  {
    List<Transaction> tx_list = node.getMemPool().getTxClusterForTransaction(tx_id);
    if (tx_list == null) return;

    logger.fine("Sending cluster for " + tx_id + " - " + tx_list.size() + " transactions");

    for(Transaction tx : tx_list)
    {
      writeMessage( PeerMessage.newBuilder()
        .setTx(tx).build());
    }
  }
  
  private void investigatePreviews(Collection<BlockPreview> list)
  {
    // Investigate them in ascending block height order
    logger.fine("Investigating previews: " + list.size());

    ListMultimap<Integer, BlockPreview> preview_map =
      MultimapBuilder.treeKeys(). linkedListValues().build();
    
    for(BlockPreview bp : list)
    {
      preview_map.put( bp.getBlockHeight(), bp);
    }
    for(BlockPreview bp : preview_map.values())
    {
      investigatePreview(bp);
    }
  }

  /** See if we want to do anything with this preview */
  private void investigatePreview(BlockPreview bp)
  {
    ChainHash hash = new ChainHash(bp.getSnowHash());
    logger.fine(String.format("Investigating preview s:%d h:%d - %s", bp.getShardId(), bp.getBlockHeight(), hash));

    if (!node.getInterestShards().contains(bp.getShardId())) return;
    ChainHash prev = new ChainHash(bp.getPrevBlockHash());

    if (node.getForgeInfo().getSummary(hash) != null)
    {
      boolean has_children = false;
      synchronized(plan_lock)
      {
        plan_block_set.remove(hash);
        pending_preview_map.remove(hash);
        if (desire_block_map.containsKey(hash))
        {
          frontier_parents.add(hash);
          has_children = true;
        }
      }
      if (has_children)
      {
        scanForBlocksToRequest(hash);
      }
      return; //already have it
    }

    boolean prev_db = (bp.getBlockHeight() == 0) || (node.getForgeInfo().getSummary(prev) != null);
    boolean should_request_block = false;
    boolean should_request_preview = false;

    synchronized(plan_lock)
    {
      pending_preview_map.remove(hash);

      if (plan_block_set.contains(hash))
      {
        // Already planned; if prev is now in DB make sure it is tracked on the frontier
        if (prev_db)
        {
          desire_block_map.put(prev, hash);
          frontier_parents.add(prev);
        }
        return;
      }

      boolean prev_plan = plan_block_set.contains(prev);
      plan_block_set.add(hash);
      desire_block_map.put(prev, hash);

      if (prev_db)
      {
        frontier_parents.add(prev);
        should_request_block = true;
      }
      else if (!prev_plan)
      {
        pending_preview_map.put(prev, System.currentTimeMillis());
        should_request_preview = true;
      }
    }

    if (should_request_block)
    {
      if ((bp.getBlockHeight() == 0) || node.getBlockIngestor(0).reserveBlock(hash))
      {
        logger.info("Requesting block: " + hash);
        writeMessage( PeerMessage.newBuilder()
          .setReqBlock(
            RequestBlock.newBuilder().setBlockHash(hash.getBytes()).build())
          .build());
      }
    }
    else if (should_request_preview)
    {
      // If we don't have a plan to get the previous block
      // and we don't have the previous block
      // then request more previews

      logger.info(String.format("Requesting preview at s:%d h:%d - %s", bp.getShardId(), bp.getBlockHeight()-1, prev));
      writeMessage( PeerMessage.newBuilder()
        .setReqPreviewChain(
          RequestPreviewChain.newBuilder()
            .setStartBlockHash( prev.getBytes() )
            .setRequestedBlocksBack( Globals.MAX_PREVIEW_CHAIN_LENGTH )
            .build()
          )
         .build());
    }

  }

  private void checkTipForInterestThing(PeerChainTip tip)
    throws ValidationException
  {
    if (tip.getHeader().getSnowHash().size() == 0) return;
    if (!tip.hasSignedHead()) return;
    if (tip.getSignedHead().getPayload().size() == 0) return;

    // We are not checking signature is by someone we care about
    // So take anything here as a pack of usual p2p lies
    SignedMessagePayload payload = MsgSigUtil.validateSignedMessage(tip.getSignedHead(), node.getParams());

    PeerTipInfo tip_info = payload.getPeerTipInfo();

    investigatePreviews(tip_info.getPreviewsList());
  }

  /**
   * Called when any block is confirmed ingested into the DB (via any link or local submission).
   * Cleans up plan/desire tracking for block_hash and advances the download frontier to its children.
   */
  public void onBlockIngested(ChainHash block_hash, ChainHash prev_hash)
  {
    if (closed) return;

    boolean has_children = false;
    synchronized(plan_lock)
    {
      plan_block_set.remove(block_hash);
      pending_preview_map.remove(block_hash);
      if (prev_hash != null)
      {
        desire_block_map.remove(prev_hash, block_hash);
        if (!desire_block_map.containsKey(prev_hash))
        {
          frontier_parents.remove(prev_hash);
        }
      }
      if (desire_block_map.containsKey(block_hash))
      {
        frontier_parents.add(block_hash);
        has_children = true;
      }
    }

    if (has_children)
    {
      scanForBlocksToRequest(block_hash);
    }
  }

  /**
   * Periodically scans the small frontier of ready parents and stale preview requests
   * so syncing recovers automatically if a block request or preview response was lost
   * or reserved by another link that closed/timed out.
   */
  public void scanReadyBlocks()
  {
    if (closed) return;

    HashSet<ChainHash> parents_to_check = new HashSet<>();
    ArrayList<Map.Entry<ChainHash, Long>> pending_snapshot;
    long now = System.currentTimeMillis();

    synchronized(plan_lock)
    {
      parents_to_check.addAll(frontier_parents);

      for(int shard_id : node.getActiveShards())
      {
        BlockIngestor bi = node.getBlockIngestor(shard_id);
        if (bi != null)
        {
          BlockSummary head = bi.getHead();
          if (head != null)
          {
            ChainHash head_hash = new ChainHash(head.getHeader().getSnowHash());
            if (desire_block_map.containsKey(head_hash))
            {
              frontier_parents.add(head_hash);
              parents_to_check.add(head_hash);
            }
          }
        }
      }

      pending_snapshot = new ArrayList<>(pending_preview_map.entrySet());
    }

    ArrayList<ChainHash> previews_to_retry = new ArrayList<>();
    for(Map.Entry<ChainHash, Long> me : pending_snapshot)
    {
      ChainHash hash = me.getKey();
      if (node.getForgeInfo().getSummary(hash) != null)
      {
        synchronized(plan_lock)
        {
          pending_preview_map.remove(hash);
          if (desire_block_map.containsKey(hash))
          {
            frontier_parents.add(hash);
            parents_to_check.add(hash);
          }
        }
      }
      else if (now - me.getValue() > PREVIEW_RETRY_TIME)
      {
        synchronized(plan_lock)
        {
          if (pending_preview_map.containsKey(hash))
          {
            pending_preview_map.put(hash, now);
            previews_to_retry.add(hash);
          }
        }
      }
    }

    for(ChainHash parent : parents_to_check)
    {
      scanForBlocksToRequest(parent);
    }

    for(ChainHash prev : previews_to_retry)
    {
      logger.info("Retrying preview request at " + prev);
      writeMessage( PeerMessage.newBuilder()
        .setReqPreviewChain(
          RequestPreviewChain.newBuilder()
            .setStartBlockHash( prev.getBytes() )
            .setRequestedBlocksBack( Globals.MAX_PREVIEW_CHAIN_LENGTH )
            .build()
          )
         .build());
    }
  }

  private void scanForBlocksToRequest(ChainHash start)
  {
    if (closed) return;

    ArrayDeque<ChainHash> queue = new ArrayDeque<>();
    HashSet<ChainHash> visited = new HashSet<>();
    queue.add(start);
    visited.add(start);

    ArrayList<ChainHash> to_request = new ArrayList<>();

    while(!queue.isEmpty())
    {
      ChainHash parent = queue.poll();
      boolean parent_present = parent.equals(ChainHash.ZERO_HASH)
        || (node.getForgeInfo().getSummary(parent) != null);
      if (!parent_present) continue;

      ArrayList<ChainHash> candidates;
      synchronized(plan_lock)
      {
        if (!desire_block_map.containsKey(parent))
        {
          frontier_parents.remove(parent);
          continue;
        }
        candidates = new ArrayList<>(desire_block_map.get(parent));
      }

      ArrayList<ChainHash> ingested_children = null;
      for(ChainHash child : candidates)
      {
        if (node.getForgeInfo().getSummary(child) != null)
        {
          if (ingested_children == null) ingested_children = new ArrayList<>();
          ingested_children.add(child);
        }
        else
        {
          if (parent.equals(ChainHash.ZERO_HASH) || node.getBlockIngestor(0).reserveBlock(child))
          {
            to_request.add(child);
          }
        }
      }

      if (ingested_children != null)
      {
        synchronized(plan_lock)
        {
          for(ChainHash child : ingested_children)
          {
            plan_block_set.remove(child);
            pending_preview_map.remove(child);
            desire_block_map.remove(parent, child);
            if (desire_block_map.containsKey(child))
            {
              frontier_parents.add(child);
              if (visited.add(child))
              {
                queue.add(child);
              }
            }
          }
          if (!desire_block_map.containsKey(parent))
          {
            frontier_parents.remove(parent);
          }
        }
      }
    }

    for(ChainHash child : to_request)
    {
      logger.info("Requesting block from desire map: " + child);
      writeMessage( PeerMessage.newBuilder()
        .setReqBlock(
          RequestBlock.newBuilder().setBlockHash(child.getBytes()).build())
        .build());
    }

  }

  /**
   * The basic plan is, keep asking about previous blocks
   * until we get to one we have heard of.  Then we start requesting the blocks.
   */
  private void considerBlockHeader(BlockHeader header, int context_shard_id)
  {
    investigatePreview( BlockchainUtil.getPreview(header) );
    int shard_id = header.getShardId();
    node.tryOpenShard(shard_id);

    if (!node.getActiveShards().contains(shard_id)) return;

    node.getDB().getBlockHeaderMap().put( header.getSnowHash(), header);
    node.getDB().getChildBlockMapSet().add(header.getPrevBlockHash(), header.getSnowHash());

  }

  public void close()
  {
    if (closed) return;
    closed=true;
    try
    {

      if (sink != null)
      {
        sink.onCompleted();
      }

      if (channel != null)
      {
        channel.shutdownNow();
        if (!channel.awaitTermination(5, TimeUnit.SECONDS))
        {
          logger.info(getLinkId() + " awaitTermination returned false.");
        }
      }
    }
    catch(Throwable e){}
  }

  public boolean isOpen()
  {
    if (last_received_message_time + 300000L < System.currentTimeMillis())
    {
      logger.info(getLinkId() + " - No message in a long time, assuming dead link");
      close();
    }
    return !closed;
  }

  public void writeMessage(PeerMessage msg)
  {
    if (!closed)
    {
      synchronized(sink)
      {
        sink.onNext(msg);
      }
    }
  }

  public String getLinkId()
  {
    return link_id;
  }

  /**
   * Might be null, if we are the server and we haven't gotten a tip yet.
   * Might be lies, we just store whatever the other side sends.
   * Might change, as the other side updates what they send
   */
  public PeerInfo getPeerInfo()
  {
    return peer_info;
  }

}

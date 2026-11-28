package eu.wohlben.qits.blobstore.control;

import eu.wohlben.qits.blobstore.testdb.BlobTables;
import java.util.HashMap;
import java.util.Map;

/**
 * {@link SegmentedProfile}'s sizes, with the blob datasource pointed at a database that holds the
 * blob tables in their qits-2248 shape: the one-row {@code blob_segment} and a {@code
 * blob_open_segment()} that reads it. That is a consumer that has bumped to a qits-2791 library and
 * not yet run {@code db/blobstore-derived-open-segment-upgrade.sql}.
 */
public class Qits2248Profile extends SegmentedProfile {

  @Override
  public Map<String, String> getConfigOverrides() {
    Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
    overrides.put("quarkus.datasource.blobs.jdbc.url", BlobTables.qits2248Url());
    return overrides;
  }
}

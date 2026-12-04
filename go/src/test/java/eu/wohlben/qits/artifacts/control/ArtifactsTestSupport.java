package eu.wohlben.qits.artifacts.control;

import eu.wohlben.qits.artifacts.persistence.GoModuleFileRepository;
import eu.wohlben.qits.artifacts.persistence.GoModuleVersionRepository;
import eu.wohlben.qits.artifacts.persistence.GoProxyDocumentRepository;
import eu.wohlben.qits.blobstore.persistence.ArtifactRecordRepository;
import eu.wohlben.qits.blobstore.persistence.ArtifactRepositoryRepository;
import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.BeforeEach;

/**
 * Empties the blob tables and this module's own tables before each test. One copy per module — see
 * the npm module's twin for why it is not shared.
 */
abstract class ArtifactsTestSupport {

  @Inject ArtifactRecordRepository records;

  @Inject ArtifactRepositoryRepository repositories;

  @Inject GoModuleFileRepository goFiles;

  @Inject GoProxyDocumentRepository goDocuments;

  @Inject GoModuleVersionRepository goVersions;

  @Inject
  @DataSource("blobs")
  AgroalDataSource blobs;

  @BeforeEach
  void reset() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              goFiles.deleteAll();
              goDocuments.deleteAll();
              goVersions.deleteAll();
              records.deleteAll();
              repositories.deleteAll();
            });
    execute("delete from blob");
    execute("delete from blob_content");
  }

  void execute(String sql) {
    try (Connection connection = blobs.getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute(sql);
    } catch (SQLException e) {
      throw new IllegalStateException(sql, e);
    }
  }
}

package eu.wohlben.qits.artifacts.control;

import eu.wohlben.qits.artifacts.persistence.GoModuleFileRepository;
import eu.wohlben.qits.blobstore.control.ArtifactAccessTracker;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Instant;

/** The Go half of access tracking, coalesced on {@link ArtifactAccessTracker#WRITE_WINDOW}. */
@ApplicationScoped
public class GoAccessTracker {

  @Inject GoModuleFileRepository files;

  /** One stored file. A derived {@code .info}, a list or a latest document is not this row's bytes. */
  @Transactional
  public void touchGoModuleFile(
      String repository, String modulePath, String version, String kind, Instant now) {
    files.touch(repository, modulePath, version, kind, ArtifactAccessTracker.cutoff(now), now);
  }
}

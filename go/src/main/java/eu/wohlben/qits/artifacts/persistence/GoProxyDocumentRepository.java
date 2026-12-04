package eu.wohlben.qits.artifacts.persistence;

import eu.wohlben.qits.artifacts.entity.GoProxyDocument;
import eu.wohlben.qits.artifacts.entity.GoProxyDocumentId;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.List;
import java.util.Optional;

/** Panache DAO for {@link GoProxyDocument}, keyed by {@code (repository, module, name)}. */
@ApplicationScoped
public class GoProxyDocumentRepository
    implements PanacheRepositoryBase<GoProxyDocument, GoProxyDocumentId> {

  public Optional<GoProxyDocument> findOne(String repository, String modulePath, String name) {
    return findByIdOptional(new GoProxyDocumentId(repository, modulePath, name));
  }

  /**
   * {@code (modulePath, name, fetchedAt)} for every document one proxy holds — the eviction plan's
   * enumeration. A projection, so the documents themselves stay in the database.
   */
  public List<Object[]> listCached(String repository) {
    return getEntityManager()
        .createQuery(
            "select d.modulePath, d.name, d.fetchedAt from GoProxyDocument d"
                + " where d.repository = :repository order by d.modulePath, d.name",
            Object[].class)
        .setParameter("repository", repository)
        .getResultList();
  }
}

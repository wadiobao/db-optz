package io.github.wadiobao.sqloptz.demo.repo;

import io.github.wadiobao.sqloptz.demo.entity.BigEventEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

/** Spring Data JPA repository demonstrating Pageable deep OFFSET and composite index leftmost prefix. */
public interface BigEventRepository extends JpaRepository<BigEventEntity, Long> {

    /**
     * Native SQL filtering only on {@code created_at} while composite index is
     * {@code idx_big_events_cat_created(category, created_at DESC)}: triggers
     * {@code LINT_INDEX_LEFTMOST_PREFIX} and async {@code EXPLAIN_SEQ_SCAN}.
     */
    @Query(
            value = "SELECT id, category, created_at FROM big_events "
                    + "WHERE created_at > NOW() - INTERVAL '30 days' "
                    + "ORDER BY id LIMIT 20",
            nativeQuery = true)
    List<Object[]> findRecentSkippingLeadingCategory();
}

package com.service.batch.database.crawling.repository;

import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.database.crawling.dto.NewsHeadline;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

@Repository
public interface NewsREP extends JpaRepository<NewsEntity, Long> {
    @Query("""
            select new com.service.batch.database.crawling.dto.NewsHeadline(n.title, n.link, n.pubDate, n.company)
            from NewsEntity n where n.pubDate >= :start and n.pubDate < :end
            order by n.pubDate desc, n.id desc
            """)
    List<NewsHeadline> headlines(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    List<NewsEntity> findTop10By();
    List<NewsEntity> findTop15BySendYnOrderByIdDesc(String sendYn);
    List<NewsEntity> findTop15BySendYnAndCategoryInOrderByIdDesc(
            @NonNull String sendYn,
            @NonNull Collection<String> categories
    );
    List<NewsEntity> findBySendYnAndCategoryInAndCreateDateAfterOrderByIdDesc(
            @NonNull String sendYn,
            @NonNull Collection<String> categories,
            @NonNull LocalDateTime createDate
    );
    @Query("select distinct n.link from NewsEntity n where n.link in :links")
    List<String> findExistingLinks(@NonNull @Param("links") Collection<String> links);

    @Query(value = "SELECT link FROM NEWS WHERE link IN (:links) FOR UPDATE", nativeQuery = true)
    List<String> findExistingLinksForUpdate(@NonNull @Param("links") Collection<String> links);

    @Query(value = """
            SELECT id FROM NEWS WHERE pubDate < :cutoff
            ORDER BY pubDate, id LIMIT :batchSize FOR UPDATE
            """, nativeQuery = true)
    List<Long> lockArchiveIds(@Param("cutoff") LocalDateTime cutoff, @Param("batchSize") int batchSize);

    // Match the former archive writer: new identity and audit times, unsent, zero counters.
    @Modifying
    @Query(value = """
            INSERT INTO OLD_NEWS
                (category, company, title, content, link, pubDate, create_date, update_date, sendYn, visitCnt, commentCnt)
            SELECT category, company, title, content, link, pubDate, :now, :now, 'n', 0, 0
            FROM NEWS WHERE id IN (:ids) ORDER BY pubDate, id
            """, nativeQuery = true)
    int copyArchiveRows(@Param("ids") List<Long> ids, @Param("now") LocalDateTime now);

    @Modifying
    @Query(value = "DELETE FROM NEWS WHERE id IN (:ids)", nativeQuery = true)
    int deleteArchivedRows(@Param("ids") List<Long> ids);
}

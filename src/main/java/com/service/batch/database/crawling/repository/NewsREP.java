package com.service.batch.database.crawling.repository;

import com.service.batch.database.crawling.entity.NewsEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

@Repository
public interface NewsREP extends JpaRepository<NewsEntity, Long> {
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
}

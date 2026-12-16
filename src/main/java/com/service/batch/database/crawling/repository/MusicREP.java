package com.service.batch.database.crawling.repository;

import com.service.batch.database.crawling.entity.MusicEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface MusicREP extends JpaRepository<MusicEntity, Long> {
    Optional<MusicEntity> findTop1ByIdOrderByIdDesc(Long id);
    Optional<MusicEntity> findTop1ByNoOrderByIdDesc(Long no);

    @Query(value = "select e from MusicEntity e order by rand() limit 1")
    Optional<MusicEntity> findMusicRand();

    @Transactional("crawlingTransactionManager")
    @Modifying
    @Query("update MusicEntity m set m.youtubeLink = :link where m.id = :id")
    void updateYoutubeLink(@Param("id") Long id, @Param("link") String link);

    List<MusicEntity> findBySlctAndNoInOrderByIdAsc(String slct, Collection<Long> numbers);
}

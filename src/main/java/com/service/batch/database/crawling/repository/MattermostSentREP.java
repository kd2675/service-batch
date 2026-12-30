package com.service.batch.database.crawling.repository;

import com.service.batch.database.crawling.entity.MattermostSentEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface MattermostSentREP extends JpaRepository<MattermostSentEntity, Long> {
}

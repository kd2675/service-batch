package com.service.batch.hotdeal;

import lombok.Getter;
import lombok.Setter;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

import java.util.Set;

@Getter
@Setter
@Component
@Validated
@ConfigurationProperties("batch.hotdeal")
public class HotdealSettings {
    private boolean enabled;
    private boolean ujuEnabled;
    private boolean ujuOriginsEnabled = true;
    private boolean thumbnailsEnabled;
    private boolean channelEnabled;
    private boolean dmEnabled;
    private boolean removePostsEnabled;
    @Min(24)
    @Max(168)
    private int retentionHours = 24;
    private boolean publishFallback;
    @Min(0)
    @Max(3)
    private int detailLimit;
    private Set<DealSource> directSources = Set.of(DealSource.RULIWEB);

    public boolean canPublish(boolean dm) {
        return enabled && (dm ? dmEnabled : channelEnabled);
    }
}

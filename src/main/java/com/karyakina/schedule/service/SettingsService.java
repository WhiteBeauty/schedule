package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.AppSetting;
import com.karyakina.schedule.repository.AppSettingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalTime;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SettingsService {

    private static final String GLOBAL_LUNCH_START_KEY = "global.lunch.start";
    private static final String GLOBAL_LUNCH_END_KEY = "global.lunch.end";
    private static final String PACE_RECALC_ENABLED_KEY = "pace.recalculation.enabled";

    private final AppSettingRepository settingRepository;

    public LocalTime[] getGlobalLunchWindow() {
        Optional<AppSetting> start = settingRepository.findBySettingKey(GLOBAL_LUNCH_START_KEY);
        Optional<AppSetting> end = settingRepository.findBySettingKey(GLOBAL_LUNCH_END_KEY);
        if (start.isEmpty() || end.isEmpty()) return null;
        try {
            return new LocalTime[]{
                    LocalTime.parse(start.get().getSettingValue()),
                    LocalTime.parse(end.get().getSettingValue())
            };
        } catch (Exception e) {
            return null;
        }
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void setGlobalLunch(LocalTime start, LocalTime end) {
        if (start == null || end == null || !start.isBefore(end)) {
            throw new IllegalArgumentException("Начало обеда должно быть раньше окончания");
        }
        upsert(GLOBAL_LUNCH_START_KEY, start.toString());
        upsert(GLOBAL_LUNCH_END_KEY, end.toString());
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void clearGlobalLunch() {
        settingRepository.findBySettingKey(GLOBAL_LUNCH_START_KEY).ifPresent(settingRepository::delete);
        settingRepository.findBySettingKey(GLOBAL_LUNCH_END_KEY).ifPresent(settingRepository::delete);
    }

    public boolean isPaceRecalculationEnabled() {
        return settingRepository.findBySettingKey(PACE_RECALC_ENABLED_KEY)
                .map(s -> Boolean.parseBoolean(s.getSettingValue()))
                .orElse(true);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void setPaceRecalculationEnabled(boolean enabled) {
        upsert(PACE_RECALC_ENABLED_KEY, Boolean.toString(enabled));
    }

    private void upsert(String key, String value) {
        AppSetting setting = settingRepository.findBySettingKey(key)
                .orElseGet(() -> AppSetting.builder().settingKey(key).build());
        setting.setSettingValue(value);
        settingRepository.save(setting);
    }
}

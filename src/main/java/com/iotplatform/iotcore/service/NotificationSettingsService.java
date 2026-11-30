package com.iotplatform.iotcore.service;

import com.iotplatform.iotcore.db.DatabaseUtils;
import com.iotplatform.iotcore.exception.ValidationException;
import com.iotplatform.iotcore.service.NotificationService.Settings;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Общие значения нормы и отклонения для публичного и внутреннего HTTP API. */
public final class NotificationSettingsService {
    private final DatabaseUtils db;

    public NotificationSettingsService(DatabaseUtils db) {
        this.db = db;
    }

    public Settings getDefaults() {
        return db.query("""
                SELECT norm, deviation FROM notification_defaults WHERE id = 1
                """, NotificationSettingsService::readSettings).getFirst();
    }

    public Settings updateDefaults(Settings settings) {
        Double norm = settings.norm();
        Double deviation = settings.deviation();
        Map<String, String> errors = new LinkedHashMap<>();
        if (norm == null && deviation == null) {
            errors.put("body", "укажите norm и/или deviation");
        }
        if (norm != null && !Double.isFinite(norm)) {
            errors.put("norm", "должно быть числом");
        }
        if (deviation != null && (!Double.isFinite(deviation) || deviation < 0)) {
            errors.put("deviation", "должно быть числом не меньше 0");
        }
        if (!errors.isEmpty()) throw new ValidationException(errors);

        return db.query("""
                UPDATE notification_defaults
                SET norm = COALESCE(?, norm), deviation = COALESCE(?, deviation)
                WHERE id = 1
                RETURNING norm, deviation
                """, NotificationSettingsService::readSettings, norm, deviation).getFirst();
    }

    private static Settings readSettings(ResultSet row) throws SQLException {
        return new Settings(row.getDouble("norm"), row.getDouble("deviation"));
    }
}

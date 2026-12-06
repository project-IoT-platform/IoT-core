package com.iotplatform.iotcore.http;
import com.iotplatform.iotcore.db.DatabaseUtils;
import com.iotplatform.iotcore.controller.*;
import com.iotplatform.iotcore.dto.*;
import com.iotplatform.iotcore.model.DeviceState;
import java.util.*;
import java.time.Instant;
import java.security.*;
import java.nio.charset.StandardCharsets;
import com.fasterxml.jackson.databind.JsonNode;
final class ProvisioningApi {
 private final DatabaseUtils db; private final TelemetryController telemetry; private final DeviceController devices;
 ProvisioningApi(DatabaseUtils db, TelemetryController telemetry, DeviceController devices){this.db=db;this.telemetry=telemetry;this.devices=devices;}
 static String encode(Object value){try{return Json.MAPPER.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
 static String token(){byte[] b=new byte[32];new SecureRandom().nextBytes(b);return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
 static String hash(String s){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
 static ApiRouter.Response out(int code,Object value){try{return new ApiRouter.Response(code,Json.MAPPER.writeValueAsBytes(value));}catch(Exception e){return new ApiRouter.Response(500,null);}}
 static ApiRouter.Response err(int code){return out(code,Map.of("error", "Request failed: "+code));}
 record Row(UUID id,UUID deviceId,String status){}
 ApiRouter.Response handle(String method,String path,byte[] body,String auth){
 if(!method.equals("POST"))return err(405);
 if(auth==null||!auth.matches("Bearer [A-Za-z0-9_-]{43}"))return err(401);
 String h=hash(auth.substring(7));
 try {JsonNode b=Json.MAPPER.readTree(body); if(b==null||!b.isObject())return err(400);
 return db.transaction(()->{
 if(path.startsWith("/api/provision/user/")){
 var owners=db.query("SELECT user_id FROM provisioning_session WHERE token_hash=? AND expires_at>now()",r->r.getObject(1,UUID.class),h);if(owners.isEmpty())return err(401);UUID owner=owners.get(0);
 if(path.equals("/api/provision/user/key"))return out(200,Map.of("provisioningKey",AccountProvisioningKey.get(db,owner)));
 if(path.endsWith("/list"))return out(200,db.query("SELECT id,hardware_id,status,device_id,last_seen,last_seen>now()-interval '30 seconds' FROM provisioning_request WHERE user_id=? ORDER BY last_seen DESC",r->{Map<String,Object> m=new LinkedHashMap<>();m.put("id",r.getObject(1));m.put("hardwareId",r.getString(2));m.put("status",r.getString(3));m.put("deviceId",r.getObject(4));m.put("lastSeen",r.getTimestamp(5).toInstant().toString());m.put("online",r.getBoolean(6));return m;},owner));
 if(!path.endsWith("/approve")&&!path.endsWith("/reject"))return err(404);
 UUID id=UUID.fromString(b.path("id").asText());var rows=db.query("SELECT id,device_id,status FROM provisioning_request WHERE id=? AND user_id=? FOR UPDATE",r->new Row(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getString(3)),id,owner);if(rows.isEmpty()||!rows.get(0).status().equals("PENDING"))return err(409);
 if(path.endsWith("/reject")){db.update("UPDATE provisioning_request SET status='REJECTED' WHERE id=?",id);return out(200,Map.of("status","REJECTED"));}
 String name=b.path("name").asText().strip();if(name.isEmpty()||name.length()>120)return err(400);UUID device=UUID.randomUUID();devices.register(new DeviceDto(device,owner,name,null,null,DeviceState.OFF,null,null));db.update("UPDATE provisioning_request SET status='ACTIVE',device_id=? WHERE id=?",device,id);return out(200,Map.of("deviceId",device));
 }
 if(path.equals("/api/provision/register")){
 String key=b.path("provisioningKey").asText(), hw=b.path("hardwareId").asText();if(!key.matches("[A-Za-z0-9_-]{43}")||!hw.matches("[A-Za-z0-9:_-]{1,128}"))return err(400);
 var owners=db.query("SELECT user_id FROM provisioning_key WHERE key_hash=?",r->r.getObject(1,UUID.class),hash(key));if(owners.isEmpty())return err(401);int inserted=db.update("INSERT INTO provisioning_request(id,user_id,hardware_id,token_hash) VALUES (?,?,?,?) ON CONFLICT DO NOTHING",UUID.randomUUID(),owners.get(0),hw,h);
 if(inserted==1){UUID event=UUID.randomUUID();String kind="device-pending";String envelope=encode(Map.of("version",1,"eventId",event,"type",kind,"payload",Map.of("userId",owners.get(0),"hardwareId",hw)));db.update("INSERT INTO notification_outbox(event_id,event_type,envelope) VALUES (?,?,?::jsonb)",event,kind,envelope);}
 }
 var rows=db.query("SELECT id,device_id,status FROM provisioning_request WHERE token_hash=? FOR UPDATE",r->new Row(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getString(3)),h);if(rows.isEmpty())return err(401);Row row=rows.get(0);
 if(path.equals("/api/provision/register")||path.equals("/api/provision/heartbeat")){if(!row.status().equals("REJECTED"))db.update("UPDATE provisioning_request SET last_seen=now() WHERE id=?",row.id());return out(200,Map.of("status",row.status()));}
 if(!path.equals("/api/provision/telemetry"))return err(404);if(!row.status().equals("ACTIVE"))return err(403);
 if(!b.path("telemetryType").isIntegralNumber()||!b.path("value").isNumber())return err(400);int type=b.path("telemetryType").asInt();double value=b.path("value").asDouble();if(type<0||type>32767||!Double.isFinite(value))return err(400);
 telemetry.receive(new TelemetryDto(row.deviceId(),Instant.now(),(short)type,value));db.update("UPDATE provisioning_request SET last_seen=now() WHERE id=?",row.id());return out(202,Map.of("status","ACTIVE"));
 });}catch(IllegalArgumentException|com.fasterxml.jackson.core.JsonProcessingException e){return err(400);}catch(Exception e){org.slf4j.LoggerFactory.getLogger(ProvisioningApi.class).error("Provisioning request failed: {}", e.getClass().getSimpleName());return err(500);}
 }
}

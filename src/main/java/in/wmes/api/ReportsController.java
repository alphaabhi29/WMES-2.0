package in.wmes.api;

import in.wmes.domain.*;
import in.wmes.repo.*;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/reports")
public class ReportsController {
    private final ProductionRunRepository runs;
    private final ShiftDefinitionRepository shifts;
    private final MachineIdleRepository idles;
    private final MachineShiftAvailabilityRepository availability;
    private final ShortageRecordRepository shortages;
    private final TimeStudyStandardRepository standards;
    private final FactoryMachineRepository machines;
    private final MasterDataRowRepository masterData;
    private final PlanningRecordRepository planningRecords;
    private final ObjectMapper mapper;

    public ReportsController(ProductionRunRepository runs, ShiftDefinitionRepository shifts,
            MachineIdleRepository idles, MachineShiftAvailabilityRepository availability,
            ShortageRecordRepository shortages, TimeStudyStandardRepository standards, FactoryMachineRepository machines,
            MasterDataRowRepository masterData, PlanningRecordRepository planningRecords, ObjectMapper mapper) {
        this.runs=runs; this.shifts=shifts; this.idles=idles; this.availability=availability;
        this.shortages=shortages; this.standards=standards; this.machines=machines;
        this.masterData=masterData; this.planningRecords=planningRecords; this.mapper=mapper;
    }

    @GetMapping("/filter-options")
    public ResponseEntity<?> filterOptions(){
        SortedSet<String> machines=new TreeSet<>(String.CASE_INSENSITIVE_ORDER),operators=new TreeSet<>(String.CASE_INSENSITIVE_ORDER),articles=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for(ProductionRun r:runs.findAll()){
            if(r.getMachine()!=null&&!r.getMachine().isBlank())machines.add(r.getMachine().trim());
            if(r.getOperatorName()!=null&&!r.getOperatorName().isBlank())operators.add(r.getOperatorName().trim());
            String article=cleanArticle(r.getArticleCode());if(!article.isBlank())articles.add(article);
        }
        return ResponseEntity.ok(Map.of("machines",machines,"operators",operators,"articles",articles));
    }

    @GetMapping("/shortage-flags")
    public ResponseEntity<?> shortageFlags() {
        List<ProductionRun> allRuns=runs.findAll();
        List<ShortageRecord> allShortages=shortages.findAll().stream()
                .filter(x -> !"DELETED".equalsIgnoreCase(x.getStatus())).toList();
        Map<Long,ProductionRun> byId=new HashMap<>();
        for(ProductionRun r:allRuns) if(r.getId()!=null) byId.put(r.getId(),r);
        List<MasterDataRow> cutParts=masterData.findByCategoryOrderBySourceSheetAscSourceRowAsc("ARTICLE_CUT_PARTS");
        Map<String,String> articleCache=new HashMap<>();
        List<String> ids=new ArrayList<>();
        Map<String,List<String>> timestampsByRunId=new LinkedHashMap<>();
        for(ProductionRun r:allRuns) {
            boolean cutting=Objects.toString(r.getComponentName(),"").startsWith("CUTTING: ");
            List<ShortageRecord> linked=linkedShortageRecordsForRun(r,cutting,allShortages,byId,cutParts,articleCache);
            List<ShortageRecord> touched=linked.stream().filter(x -> isShortagePartTouchedForRun(r, x)).toList();
            if(!touched.isEmpty() && r.getId()!=null) {
                String runId=r.getId().toString(); ids.add(runId);
                timestampsByRunId.put(runId,touched.stream().map(x -> x.getCreatedAt()==null?"":x.getCreatedAt().toString()).filter(v -> !v.isBlank()).toList());
            }
        }
        return ResponseEntity.ok(Map.of("runIds",ids,"timestampsByRunId",timestampsByRunId));
    }

    @GetMapping("/shift-performance")
    public ResponseEntity<?> shiftPerformance(
            @RequestParam @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate fromDate,
            @RequestParam @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate toDate,
            @RequestParam(required=false) String shift,
            @RequestParam(required=false) String section,
            @RequestParam(required=false) String machine,
            @RequestParam(required=false) String article,
            @RequestParam(required=false) String operator) {
        if(toDate.isBefore(fromDate)) return ResponseEntity.badRequest().body(Map.of("error","To Date must be on or after From Date."));
        if(ChronoUnit.DAYS.between(fromDate,toDate)>366) return ResponseEntity.badRequest().body(Map.of("error","Select a date range of 366 days or less."));
        List<ShiftDefinition> defs=shifts.findByActiveTrueOrderByStartTimeAsc();
        List<ProductionRun> allRuns=runs.findAll();
        List<MachineIdle> allIdle=idles.findAll();
        // Historical shortage records remain reportable after resolution; only deleted rows are excluded.
        List<ShortageRecord> allShortages=shortages.findAll().stream()
                .filter(x -> !"DELETED".equalsIgnoreCase(x.getStatus())).toList();
        List<TimeStudyStandard> allStandards=standards.findByActiveTrueOrderByArticleCodeAscPartTypeAscPartNameAsc();
        Map<Long,ProductionRun> shiftRunsById=new HashMap<>();
        for (ProductionRun candidate : allRuns) if (candidate.getId()!=null) shiftRunsById.put(candidate.getId(), candidate);
        List<MasterDataRow> shiftArticleCutParts=masterData.findByCategoryOrderBySourceSheetAscSourceRowAsc("ARTICLE_CUT_PARTS");
        Map<String,String> shiftArticleNameCache=new HashMap<>();
        // Report filters are shift-date filters. A shift dated 5 Dec may
        // legitimately contain production segments whose calendar timestamps
        // fall on 6 Dec after midnight. Iterate only the selected shift dates;
        // each shift window itself extends into the following day when needed.
        LocalDate lastShiftDate=toDate;
        Map<String,MachineShiftAvailability> availMap=new HashMap<>();
        for(LocalDate d=fromDate;!d.isAfter(lastShiftDate);d=d.plusDays(1)) {
            for(ShiftDefinition def:defs) {
                if(!blank(shift)&&!"ALL".equalsIgnoreCase(shift)&&!def.getName().equalsIgnoreCase(shift)) continue;
                for(MachineShiftAvailability a:availability.findByAvailabilityDateAndShiftNameOrderByMachineNameAsc(d,def.getName()))
                    availMap.put(a.getMachineName().toLowerCase(Locale.ROOT)+"|"+d+"|"+def.getName().toLowerCase(Locale.ROOT),a);
            }
        }
        LocalDateTime now=LocalDateTime.now(ZoneId.of("Asia/Kolkata"));
        List<Map<String,Object>> rows=new ArrayList<>();
        for(LocalDate d=fromDate;!d.isAfter(lastShiftDate);d=d.plusDays(1)) {
            for(ShiftDefinition def:defs) {
                if(!blank(shift)&&!"ALL".equalsIgnoreCase(shift)&&!def.getName().equalsIgnoreCase(shift)) continue;
                LocalDateTime ss=d.atTime(def.getStartTime());
                LocalDateTime se=d.atTime(def.getEndTime()); if(!def.getEndTime().isAfter(def.getStartTime())) se=se.plusDays(1);
                // Do not filter by shiftDate here. An overnight shift can start on
                // the previous calendar date while the production entry itself is
                // on fromDate. The authoritative date filter is run.startAt below.
                for(ProductionRun run:allRuns) {
                    boolean cutting=Objects.toString(run.getComponentName(),"").startsWith("CUTTING: ");
                    String sec=cutting?"CUTTING":"FALZONI";
                    if(!blank(section)&&!"ALL".equalsIgnoreCase(section)&&!sec.equalsIgnoreCase(section)) continue;
                    if(!blank(machine)&&!contains(run.getMachine(),machine)) continue;
                    if(!blank(article)&&!contains(cleanArticle(run.getArticleCode()),article)) continue;
                    if(!blank(operator)&&!contains(run.getOperatorName(),operator)) continue;
                    LocalDateTime rs=run.getStartAt(); if(rs==null) continue;
                    // Filter by the configured shift's start date, not planning date
                    // or the run's calendar start date. This includes after-midnight
                    // segments (e.g. 6 Dec 00:30) in the C shift dated 5 Dec.
                    if(d.isBefore(fromDate)||d.isAfter(toDate)) continue;
                    LocalDateTime re=run.getEndAt(); boolean inProgress="IN_PROGRESS".equalsIgnoreCase(run.getStatus());
                    LocalDateTime effectiveEnd;
                    // A107: shift reports count only the part of a run that has actually
                    // elapsed inside this configured shift window. Never project an
                    // in-progress run forward to the shift end.
                    if(inProgress) effectiveEnd=min(now,se);
                    else effectiveEnd=re;
                    // First use actual timestamp overlap with the configured shift.
                    // Some valid production entries are saved with an assigned shift
                    // but a timestamp a minute or two outside the configured boundary
                    // (and some completed entries have identical start/end timestamps).
                    // The production history sections retain these records by their
                    // saved assignment. Preserve them in this report as well instead
                    // of silently dropping them because their duration is zero or the
                    // timestamp narrowly misses the shift window.
                    boolean hasWindowOverlap = effectiveEnd!=null && effectiveEnd.isAfter(rs) && rs.isBefore(se) && effectiveEnd.isAfter(ss);
                    LocalDate runShiftDate = rs.toLocalDate();
                    if (!def.getEndTime().isAfter(def.getStartTime())
                            && rs.toLocalTime().isBefore(def.getEndTime())) {
                        runShiftDate = runShiftDate.minusDays(1);
                    }
                    boolean assignedShiftFallback = !hasWindowOverlap
                            && run.getShift()!=null
                            && run.getShift().equalsIgnoreCase(def.getName())
                            && runShiftDate.equals(d)
                            && effectiveEnd!=null;
                    if(!hasWindowOverlap && !assignedShiftFallback) continue;
                    LocalDateTime from, to;
                    long overlapSec;
                    long idleSec;
                    if (hasWindowOverlap) {
                        from=max(rs,ss); to=min(effectiveEnd,se);
                        if(!to.isAfter(from)) {
                            if (!assignedShiftFallback) continue;
                            from=rs; to=effectiveEnd;
                        }
                        overlapSec=Math.max(0,Duration.between(from,to).getSeconds());
                        idleSec=idleOverlap(allIdle,run.getMachine(),from,to);
                    } else {
                        // Assigned-shift fallback: retain the saved production record
                        // and its full recorded output. A zero-duration completion is
                        // a valid row, not a reason to omit the run from analytics.
                        from=rs; to=effectiveEnd;
                        overlapSec=Math.max(0,Duration.between(from,to).getSeconds());
                        idleSec=idleOverlap(allIdle,run.getMachine(),from,to);
                    }
                    long productiveSec=Math.max(0,overlapSec-idleSec);
                    long fullRunSec=Duration.between(rs,inProgress?now:re).getSeconds();
                    long fullIdleSec=idleOverlap(allIdle,run.getMachine(),rs,inProgress?now:re);
                    long fullProductiveSec=Math.max(1,fullRunSec-fullIdleSec);
                    double share=assignedShiftFallback?1d:(double)productiveSec/fullProductiveSec;
                    boolean estimated=inProgress;
                    Double lengthM=null; Integer qty=null; Double expectedLengthM=null;
                    TimeStudyStandard standard=findStandard(allStandards,run,cutting);
                    if(cutting) {
                        if(run.getQuantity()!=null) qty=(int)Math.round(run.getQuantity()*share);
                    } else if(inProgress) {
                        if(standard!=null) { expectedLengthM=standard.getRateMmPerSecond()*productiveSec/1000.0; lengthM=expectedLengthM; }
                    } else if(run.getTotalLength()!=null) {
                        lengthM=run.getTotalLength()*share;
                        if(standard!=null) expectedLengthM=standard.getRateMmPerSecond()*productiveSec/1000.0;
                    }
                    // A108: Shift Report damage reflects the still-open shortage balance,
                    // not the original shortage and not only completed production runs.
                    // Cutting is reported in pieces; Falzoni converts the linked cutting
                    // shortage into metres using the matching ARTICLE_CUT_PARTS size length.
                    // Report historical shortage occurrence even after the shortage is resolved.
                    double historicalDamage = calculateDamageQuantity(run, cutting, allShortages,
                            shiftRunsById, shiftArticleCutParts, shiftArticleNameCache);
                    double damage = historicalDamage * share;
                    Double quality=null;
                    if(cutting&&qty!=null&&qty>0) quality=Math.max(0,Math.min(100,(qty-damage)/qty*100.0));
                    else if(!cutting&&lengthM!=null&&lengthM>0) quality=Math.max(0,Math.min(100,(lengthM-damage)/lengthM*100.0));
                    Double performance=null;
                    if(!cutting&&standard!=null&&expectedLengthM!=null&&expectedLengthM>0&&lengthM!=null)
                        performance=Math.max(0,lengthM/expectedLengthM*100.0);
                    MachineShiftAvailability av=availMap.get(Objects.toString(run.getMachine(),"").toLowerCase(Locale.ROOT)+"|"+d+"|"+def.getName().toLowerCase(Locale.ROOT));
                    Double machineAvail=av==null?null:("AVAILABLE".equalsIgnoreCase(av.getAvailability())?100d:0d);
                    long shiftSec=Duration.between(ss,se).getSeconds();
                    long shiftIdleSec=idleOverlap(allIdle,run.getMachine(),ss,se);
                    Double availabilityPct=machineAvail==null?null:(machineAvail==0?0d:Math.max(0,Math.min(100,(shiftSec-shiftIdleSec)/(double)shiftSec*100.0)));
                    Double utilizationPct=shiftSec==0?null:round(productiveSec/(double)shiftSec*100.0);
                    Double oee=(availabilityPct!=null&&performance!=null&&quality!=null)?availabilityPct*performance*quality/10000.0:null;
                    Map<String,Object> row=new LinkedHashMap<>();
                    row.put("shiftDate",d.toString()); row.put("shift",def.getName()); row.put("section",sec);
                    row.put("runId",run.getId()); row.put("sfKey",run.getSfKey());
                    row.put("productionEntryDate",rs.toLocalDate().toString());
                    row.put("productionStartAt",rs.toString());
                    row.put("productionEndAt",re==null?null:re.toString());
                    row.put("article",cleanArticle(run.getArticleCode()));
                    row.put("planNo",plan(run.getSfKey())); row.put("slNo",sl(run.getSfKey()));
                    row.put("part",cutting?Objects.toString(run.getComponentName(),"").replaceFirst("^CUTTING: ",""):run.getComponentName());
                    row.put("machine",run.getMachine()); row.put("operator",run.getOperatorName());
                    row.put("startAt",from.toString()); row.put("segmentEnd",to.toString()); row.put("status",run.getStatus());
                    row.put("runMinutes",round(productiveSec/60d)); row.put("idleMinutes",0d); row.put("recordType","PRODUCTION");
                    row.put("quantity",qty); row.put("lengthMeters",lengthM==null?null:round(lengthM));
                    row.put("expectedLengthMeters",expectedLengthM==null?null:round(expectedLengthM)); row.put("damageQuantity",round(damage));
                    row.put("damageUnit",cutting?"pcs":"m");
                    List<ShortageRecord> linkedShortages = linkedShortageRecordsForRun(run, cutting, allShortages,
                            shiftRunsById, shiftArticleCutParts, shiftArticleNameCache);
                    // A113: a shortage is shown as YES only after its supplementary shortage part
                    // has actually been started/touched. Merely creating a shortage at primary
                    // Cutting completion does not mark the primary production as shortage-worked.
                    List<ShortageRecord> touchedShortages = linkedShortages.stream().filter(x -> isShortagePartTouchedForRun(run, x)).toList();
                    row.put("hasShortage", !touchedShortages.isEmpty());
                    row.put("shortageStatus",shortageStatusForRecords(touchedShortages));
                    // Reports display only a YES/NO shortage flag. Detailed shortage
                    // records and timestamps remain in the Cutting/Falzoni section views.
                    Double damagePercent=cutting?(qty!=null&&qty>0?round(damage/qty*100d):null):(lengthM!=null&&lengthM>0?round(damage/lengthM*100d):null);
                    row.put("damagePercent",damagePercent);
                    row.put("availabilityPercent",availabilityPct==null?null:round(availabilityPct)); row.put("utilizationPercent",utilizationPct);
                    row.put("performancePercent",performance==null?null:round(performance));
                    row.put("qualityPercent",quality==null?null:round(quality)); row.put("oeePercent",oee==null?null:round(oee));
                    row.put("estimated",estimated); row.put("availabilityStatus",av==null?"NOT_RECORDED":av.getAvailability());
                    rows.add(row);
                }
            }
        }
        // A107: report idle/breakdown time by intersection with each selected shift
        // window, not by the shift label/date stored when the idle event was created.
        // This correctly clips an idle event beginning before shift start or ending
        // after shift end, and includes events that cross into the selected shift.
        Map<String,String> machineSections=new HashMap<>();
        for(FactoryMachine fm:machines.findByActiveTrueOrderByNameAsc()) machineSections.put(fm.getName().toLowerCase(Locale.ROOT),fm.getSection());
        Map<String,Map<String,Object>> idleGroups=new LinkedHashMap<>();
        Set<String> reportMachines=new HashSet<>();
        for(Map<String,Object> productionRow:rows) if("PRODUCTION".equals(productionRow.get("recordType"))) reportMachines.add(Objects.toString(productionRow.get("machine"),"").toLowerCase(Locale.ROOT));
        for(LocalDate d=fromDate;!d.isAfter(toDate);d=d.plusDays(1)) {
            for(ShiftDefinition def:defs) {
                if(!blank(shift)&&!"ALL".equalsIgnoreCase(shift)&&!def.getName().equalsIgnoreCase(shift)) continue;
                LocalDateTime ss=d.atTime(def.getStartTime());
                LocalDateTime se=d.atTime(def.getEndTime()); if(!def.getEndTime().isAfter(def.getStartTime())) se=se.plusDays(1);
                // Do not include future portions of a currently running shift.
                LocalDateTime shiftEnd=min(se,now);
                if(!shiftEnd.isAfter(ss)) continue;
                for(MachineIdle idle:allIdle) {
                    if(idle.getStartAt()==null) continue;
                    // A117: idle/breakdown date filters use the actual idle-entry time.
                    LocalDate idleEntryDate=idle.getStartAt().toLocalDate();
                    // Filter downtime by the shift date it overlaps, not its calendar
                    // entry date, so overnight downtime is included with its parent shift.
                    String machineName=Objects.toString(idle.getMachine(),"");
                    if(!blank(machine)&&!contains(machineName,machine)) continue;
                    if(!blank(operator)&&!contains(idle.getOperatorName(),operator)) continue;
                    if(!blank(article)&&!reportMachines.contains(machineName.toLowerCase(Locale.ROOT))) continue;
                    String sec=machineSections.getOrDefault(machineName.toLowerCase(Locale.ROOT),"FALZONI");
                    if(!blank(section)&&!"ALL".equalsIgnoreCase(section)&&!sec.equalsIgnoreCase(section)) continue;
                    LocalDateTime idleEnd=idle.getEndAt()==null?now:idle.getEndAt();
                    LocalDateTime a=max(idle.getStartAt(),ss),b=min(idleEnd,shiftEnd);
                    if(!b.isAfter(a)) continue;
                    String key=machineName.toLowerCase(Locale.ROOT)+"|"+d+"|"+def.getName().toLowerCase(Locale.ROOT);
                    Map<String,Object> g=idleGroups.get(key);
                    if(g==null){g=new LinkedHashMap<>();g.put("shiftDate",d.toString());g.put("entryDate",idle.getStartAt().toLocalDate().toString());g.put("shift",def.getName());g.put("section",sec);g.put("article","");g.put("planNo","");g.put("slNo","");g.put("part","Downtime");g.put("machine",machineName);g.put("operator",idle.getOperatorName());g.put("startAt",a.toString());g.put("segmentEnd",b.toString());g.put("runMinutes",0d);g.put("idleMinutes",0d);g.put("quantity",null);g.put("lengthMeters",null);g.put("damageQuantity",0d);g.put("damageUnit","m");g.put("availabilityStatus","IDLE_RECORDED");g.put("utilizationPercent",null);g.put("availabilityPercent",null);g.put("performancePercent",null);g.put("qualityPercent",null);g.put("oeePercent",null);g.put("estimated",idle.getEndAt()==null);g.put("status",idle.getStatus());g.put("recordType","IDLE");g.put("idleIntervals",new ArrayList<LocalDateTime[]>());idleGroups.put(key,g);}
                    @SuppressWarnings("unchecked") List<LocalDateTime[]> intervals=(List<LocalDateTime[]>)g.get("idleIntervals"); intervals.add(new LocalDateTime[]{a,b});
                    if(a.toString().compareTo(Objects.toString(g.get("startAt")))<0)g.put("startAt",a.toString());
                    if(b.toString().compareTo(Objects.toString(g.get("segmentEnd")))>0)g.put("segmentEnd",b.toString());
                }
            }
        }
        for(Map<String,Object> g:idleGroups.values()) {
            @SuppressWarnings("unchecked") List<LocalDateTime[]> intervals=(List<LocalDateTime[]>)g.remove("idleIntervals");
            intervals.sort(Comparator.comparing(x->x[0])); long seconds=0; LocalDateTime a=null,b=null;
            for(LocalDateTime[] interval:intervals){if(a==null){a=interval[0];b=interval[1];}else if(!interval[0].isAfter(b)){b=max(b,interval[1]);}else{seconds+=Duration.between(a,b).getSeconds();a=interval[0];b=interval[1];}}
            if(a!=null)seconds+=Duration.between(a,b).getSeconds(); g.put("idleMinutes",round(seconds/60d)); rows.add(g);
        }
        Map<String,Object> out=new LinkedHashMap<>(); out.put("rows",rows); out.put("shifts",defs.stream().map(ShiftDefinition::getName).toList());
        out.put("recordCount",rows.size()); out.put("note","Production Entry Date is the actual ProductionRun.startAt calendar date; Shift Date is retained separately for shift traceability. Shortage Entry Timestamp is read from the persisted ShortageRecord.createdAt and associated to supplementary runs by the explicit SUPP shortage ID. Shift report production and idle durations are clipped to the configured shift start/end boundaries; in-progress records are counted only up to the current time. A109 reports historical shortages even after resolution: Cutting in pieces and Falzoni in metres. Original shortage quantities remain visible after closure. Completed run output and damage are apportioned across overlapping shifts by productive time. In-progress Falzoni length is estimated from the A35 Time Study rate. Cutting quantity is reported from recorded quantities; no cycle-time standard exists to estimate unfinished pieces. OEE is shown only when all required components are available.");
        return ResponseEntity.ok(out);
    }

    @GetMapping("/incentives")
    public ResponseEntity<?> incentives(@RequestParam @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate fromDate,
            @RequestParam @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate toDate,
            @RequestParam(required=false) String shift,@RequestParam(required=false) String operator,
            @RequestParam(required=false) String article,@RequestParam(required=false) String section,
            @RequestParam(required=false) String machine) {
        if(toDate.isBefore(fromDate)) return ResponseEntity.badRequest().body(Map.of("error","To Date must be on or after From Date."));
        if(ChronoUnit.DAYS.between(fromDate,toDate)>366) return ResponseEntity.badRequest().body(Map.of("error","Select a date range of 366 days or less."));
        List<ShiftDefinition> defs=shifts.findByActiveTrueOrderByStartTimeAsc();
        List<ProductionRun> all=runs.findAll();
        List<MachineIdle> allIdle=idles.findAll();
        List<TimeStudyStandard> stds=standards.findByActiveTrueOrderByArticleCodeAscPartTypeAscPartNameAsc();
        List<ShortageRecord> damageRecords=shortages.findAll().stream()
                .filter(x -> !"DELETED".equalsIgnoreCase(x.getStatus())).toList();
        Map<Long,ProductionRun> runsById=new HashMap<>();
        for(ProductionRun candidate:all) if(candidate.getId()!=null) runsById.put(candidate.getId(),candidate);
        List<MasterDataRow> articleCutPartRows=masterData.findByCategoryOrderBySourceSheetAscSourceRowAsc("ARTICLE_CUT_PARTS");
        Map<String,String> articleNameCache=new HashMap<>();
        LocalDateTime now=LocalDateTime.now(ZoneId.of("Asia/Kolkata"));
        List<Map<String,Object>> rows=new ArrayList<>();

        // Incentive statements are shift-segment based. A run crossing a configured
        // shift handover is split by productive seconds and attributed to the operator
        // who started it before the handover and the operator who completed it after.
        for(ProductionRun r:all) {
            LocalDateTime rs=r.getStartAt();
            if(rs==null) continue;
            boolean cutting=Objects.toString(r.getComponentName(),"").startsWith("CUTTING: ");
            String rowSection=cutting?"CUTTING":"FALZONI";
            if(!blank(section)&&!"ALL".equalsIgnoreCase(section)&&!rowSection.equalsIgnoreCase(section)) continue;
            if(!contains(cleanArticle(r.getArticleCode()),Objects.toString(article,""))
                    ||!contains(r.getMachine(),Objects.toString(machine,""))) continue;

            boolean inProgress="IN_PROGRESS".equalsIgnoreCase(r.getStatus());
            LocalDateTime end=inProgress?now:r.getEndAt();
            // A completed record with equal start/end timestamps still carries valid
            // recorded output (common for quick Falzoni operations); retain it.
            if(end==null||end.isBefore(rs)) continue;

            List<LocalDateTime> cuts=new ArrayList<>();
            cuts.add(rs);
            if(end.isAfter(rs)) {
                LocalDate firstDate=rs.toLocalDate().minusDays(1);
                LocalDate lastDate=end.toLocalDate().plusDays(1);
                for(LocalDate d=firstDate;!d.isAfter(lastDate);d=d.plusDays(1)) {
                    for(ShiftDefinition def:defs) {
                        LocalDateTime boundary=d.atTime(def.getEndTime());
                        if(boundary.isAfter(rs)&&boundary.isBefore(end)) cuts.add(boundary);
                    }
                }
            }
            cuts.add(end);
            cuts=cuts.stream().distinct().sorted().toList();

            String startOperator=Objects.toString(r.getOperatorName(),"").trim();
            String completionOperator=Objects.toString(r.getCompletionOperatorName(),"").trim();
            boolean hasHandover=cuts.size()>2&&!completionOperator.isBlank()
                    &&!completionOperator.equalsIgnoreCase(startOperator);
            List<LocalDateTime[]> segments=new ArrayList<>();
            if(cuts.size()==1) segments.add(new LocalDateTime[]{rs,rs});
            else for(int i=0;i<cuts.size()-1;i++) segments.add(new LocalDateTime[]{cuts.get(i),cuts.get(i+1)});

            long[] productiveSeconds=new long[segments.size()];
            long totalProductive=0;
            for(int i=0;i<segments.size();i++) {
                LocalDateTime a=segments.get(i)[0], b=segments.get(i)[1];
                long raw=Math.max(0,Duration.between(a,b).getSeconds());
                productiveSeconds[i]=Math.max(0,raw-idleOverlap(allIdle,r.getMachine(),a,b));
                totalProductive+=productiveSeconds[i];
            }
            TimeStudyStandard st=findStandard(stds,r,cutting);
            Double fullActual=inProgress?null:(cutting?(r.getQuantity()==null?null:round(r.getQuantity())):
                    (r.getTotalLength()==null?null:round(r.getTotalLength())));
            double fullDamage=calculateDamageQuantity(r,cutting,damageRecords,runsById,
                    articleCutPartRows,articleNameCache);

            for(int i=0;i<segments.size();i++) {
                LocalDateTime a=segments.get(i)[0], b=segments.get(i)[1];
                LocalDateTime probe=b.isAfter(a)?a.plusSeconds(Math.max(0,Duration.between(a,b).getSeconds()/2)):a;
                ShiftContext segmentContext=findShiftContext(probe,defs);
                String segmentShift=segmentContext==null?Objects.toString(r.getShift(),"UNASSIGNED"):segmentContext.shiftName();
                LocalDate segmentShiftDate=segmentContext==null?a.toLocalDate():segmentContext.shiftDate();
                if(segmentShiftDate.isBefore(fromDate)||segmentShiftDate.isAfter(toDate)) continue;
                if(!blank(shift)&&!"ALL".equalsIgnoreCase(shift)&&!shift.equalsIgnoreCase(segmentShift)) continue;

                String segmentOperator=(hasHandover&&i>0)?completionOperator:startOperator;
                if(!contains(segmentOperator,Objects.toString(operator,""))) continue;
                double share=totalProductive>0?(double)productiveSeconds[i]/(double)totalProductive:(i==0?1d:0d);
                Double actual=fullActual==null?null:round(fullActual*share);
                Double standardOutput=st==null||(cutting&&!st.getRateUnit().startsWith("PCS_PER_"))?null:
                        round(st.getRateMmPerSecond()*productiveSeconds[i]/(cutting?1d:1000d));
                Double efficiency=(!inProgress&&actual!=null&&standardOutput!=null&&standardOutput>0)?
                        round(actual/standardOutput*100d):null;
                double damage=round(fullDamage*share);

                Map<String,Object> m=new LinkedHashMap<>();
                m.put("productionId",r.getId());m.put("segmentIndex",i+1);m.put("segmentCount",segments.size());
                m.put("productionEntryDate",rs.toLocalDate().toString());
                m.put("productionStartAt",rs.toString());m.put("productionEndAt",end.toString());
                m.put("segmentStartAt",a.toString());m.put("segmentEndAt",b.toString());
                LocalDate originalPlanningDate=planningDate(r);
                m.put("planDate",originalPlanningDate==null?null:originalPlanningDate.toString());
                m.put("planningDate",originalPlanningDate==null?null:originalPlanningDate.toString());
                m.put("shiftDate",segmentShiftDate.toString());
                m.put("planNo",plan(r.getSfKey()));m.put("slNo",sl(r.getSfKey()));
                m.put("article",cleanArticle(r.getArticleCode()));
                m.put("sfPart",Objects.toString(r.getComponentName(),"").replaceFirst("^CUTTING: ",""));
                m.put("machine",r.getMachine());m.put("operator",segmentOperator);
                m.put("operatorAtStart",startOperator);m.put("operatorAtCompletion",completionOperator);
                m.put("shift",segmentShift);m.put("section",rowSection);
                m.put("runMinutes",round(productiveSeconds[i]/60d));
                m.put("lengthMeters",cutting?null:actual);m.put("quantity",cutting?actual:null);
                m.put("standardLengthMeters",cutting?null:standardOutput);m.put("standardQuantity",cutting?standardOutput:null);
                m.put("actualOutput",actual);m.put("standardOutput",standardOutput);
                m.put("eligibleOutput",actual==null||standardOutput==null?0d:round(Math.max(0,actual-standardOutput)));
                m.put("outputUnit",cutting?"pcs":"m");m.put("estimatedLengthMeters",inProgress&&!cutting?standardOutput:null);
                m.put("efficiencyPercent",efficiency);m.put("incentivePercentage",efficiency);
                m.put("damageQuantity",damage);m.put("status",r.getStatus());m.put("estimated",inProgress);
                m.put("timeStudyUnit",st==null?"":st.getRateUnit());
                m.put("standardMissing",st==null||(cutting&&!st.getRateUnit().startsWith("PCS_PER_")));
                m.put("handoverSplit",hasHandover);m.put("outputSharePercent",round(share*100d));
                rows.add(m);
            }
        }
        rows.sort(Comparator.comparing(x->Objects.toString(x.get("planDate"),"")
                +String.format(Locale.ROOT,"%012d",((Number)x.getOrDefault("productionId",0)).longValue())
                +String.format(Locale.ROOT,"%04d",((Number)x.getOrDefault("segmentIndex",1)).intValue())));
        Map<String,Object> out=new LinkedHashMap<>();out.put("rows",rows);out.put("recordCount",rows.size());
        out.put("shifts",defs.stream().map(ShiftDefinition::getName).toList());
        out.put("basis","Rows are split at configured shift handovers. Output and damage are allocated by productive seconds. The operator at start is credited before handover and the recorded completion operator after handover. Completed zero-duration records remain visible; they are not payable where productive duration or a valid Time Study standard is required. Falzoni output is metres and Cutting output is pieces. Productive time excludes recorded machine idle/downtime. A98 damage is sourced from Production Shortage records: Cutting is measured in pieces and Falzoni converts the corresponding size-side shortage into metres using ARTICLE_CUT_PARTS master lengths. In-progress output is estimated and not payable.");
        return ResponseEntity.ok(out);
    }

    private record ShiftContext(LocalDate shiftDate,String shiftName) {}
    private ShiftContext findShiftContext(LocalDateTime start,List<ShiftDefinition> defs) {
        for(LocalDate candidate:List.of(start.toLocalDate(),start.toLocalDate().minusDays(1))) {
            for(ShiftDefinition def:defs) {
                LocalDateTime from=candidate.atTime(def.getStartTime());
                LocalDateTime to=candidate.atTime(def.getEndTime());
                if(!def.getEndTime().isAfter(def.getStartTime())) to=to.plusDays(1);
                if(!start.isBefore(from)&&start.isBefore(to)) return new ShiftContext(candidate,def.getName());
            }
        }
        return null;
    }

    /**
     * A98: damage is sourced from Production Shortage records.
     * Cutting shortage quantities are pieces and are linked by source production ID.
     * Falzoni damage converts those same shortage pieces to metres using the
     * ARTICLE_CUT_PARTS length for the SF Part produced by this Falzoni run.
     */
    /**
     * A108: Shift Performance damage uses only the outstanding shortage balance.
     * Cutting damage is pieces. Falzoni damage is the same linked shortage converted
     * to metres using the Article/Cutting Part/SF Part/size-side master length.
     */
    private List<ShortageRecord> linkedShortageRecordsForRun(ProductionRun target, boolean cutting,
            List<ShortageRecord> shortageRows, Map<Long,ProductionRun> runsById,
            List<MasterDataRow> articleCutPartRows, Map<String,String> articleNameCache) {
        if (target == null || target.getId() == null) return List.of();
        List<ShortageRecord> linked = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        // A116: supplementary Falzoni and Cutting runs are linked by the exact
        // shortage ID embedded in sfKey (_SUPP-{shortageId}). Resolve this direct
        // association before the primary-run Article/Plan/SL matching below.
        // This is essential for supplementary Falzoni rows: their Plan/SL tokens
        // can differ from the originating Cutting row, but the shortage ID is exact.
        Long supplementaryIdFromKey = supplementaryShortageId(target.getSfKey());
        if (supplementaryIdFromKey != null) {
            Long shortageId = supplementaryIdFromKey;
                for (ShortageRecord shortage : shortageRows) {
                    if (Objects.equals(shortage.getId(), shortageId)
                            && !"DELETED".equalsIgnoreCase(Objects.toString(shortage.getStatus(), ""))) {
                        linked.add(shortage);
                        return linked;
                    }
                }
        }
        if (cutting) {
            for (ShortageRecord x : shortageRows) {
                if (Objects.equals(Objects.toString(x.getSourceRunKey(), ""), target.getId().toString())
                        && (x.getId() == null || seen.add(x.getId()))) linked.add(x);
            }
            Long supplementaryId = supplementaryShortageId(target.getSfKey());
            if (supplementaryId != null) {
                for (ShortageRecord x : shortageRows)
                    if (Objects.equals(x.getId(), supplementaryId) && (x.getId() == null || seen.add(x.getId()))) linked.add(x);
            }
            return linked;
        }
        LocalDate targetDate = planningDate(target);
        String targetPlan = plan(target.getSfKey());
        String targetSl = sl(target.getSfKey());
        String targetArticle = cleanArticle(target.getArticleCode());
        String targetSfPart = Objects.toString(target.getComponentName(), "").trim();
        if (targetDate == null || targetSfPart.isBlank()) return List.of();
        for (ShortageRecord x : shortageRows) {
            if (x.getId() != null && !seen.add(x.getId())) continue;
            ProductionRun source = null;
            try { source = runsById.get(Long.valueOf(Objects.toString(x.getSourceRunKey(), "").trim())); }
            catch (Exception ignored) { }
            if (source == null || !Objects.toString(source.getComponentName(), "").startsWith("CUTTING: ")) continue;
            if (!cleanArticle(source.getArticleCode()).equalsIgnoreCase(targetArticle)
                    || !Objects.equals(planningDate(source), targetDate)
                    || !samePlanningToken(plan(source.getSfKey()), targetPlan)
                    || !samePlanningToken(sl(source.getSfKey()), targetSl)) continue;
            String cp = source.getComponentName().substring("CUTTING: ".length()).trim();
            String articleName = resolvePlanningArticleName(source, articleNameCache);
            if (articleName.isBlank()) continue;
            if (findArticleCutPartMasterRow(articleCutPartRows, articleName, cp, targetSfPart) != null) linked.add(x);
        }
        return linked;
    }

    /**
     * A115: a production row is marked YES only when that exact row is a
     * supplementary production run for the shortage. The primary production
     * run may own/create the shortage record, but must remain NO. Both
     * supplementary Falzoni and supplementary Cutting runs carry _SUPP-{id}
     * in sfKey, which is the authoritative run-to-shortage association.
     */
    private boolean isShortagePartTouchedForRun(ProductionRun run, ShortageRecord shortage) {
        if (run == null || shortage == null || shortage.getId() == null) return false;
        String key = Objects.toString(run.getSfKey(), "");
        Long supplementaryId = supplementaryShortageId(key);
        boolean exactSupplementaryRun = Objects.equals(supplementaryId, shortage.getId());
        // The existence of the exact supplementary production run is the evidence
        // that the shortage part was touched. Do not hide its original entry time
        // just because a status transition was missed or the shortage was resolved.
        return exactSupplementaryRun;
    }

    private boolean isShortagePartTouched(ShortageRecord shortage) {
        if (shortage == null) return false;
        String status=Objects.toString(shortage.getStatus(), "PENDING").trim().toUpperCase(Locale.ROOT);
        // PENDING is the automatically-created shortage only; supplementary Falzoni/Cutting
        // work moves it to IN_SUPPLEMENTARY_FALZONI, AWAITING_CUTTING or RESOLVED.
        return !status.isBlank() && !"PENDING".equals(status) && !"DELETED".equals(status);
    }

    private String shortageStatusForRecords(List<ShortageRecord> linked) {
        if (linked == null || linked.isEmpty()) return "—";
        return linked.stream().anyMatch(x -> x.getRemainingShortage() > 0.000001) ? "OPEN" : "RESOLVED";
    }

    private String shortageStatusForRun(ProductionRun target, boolean cutting,
            List<ShortageRecord> shortageRows, Map<Long,ProductionRun> runsById,
            List<MasterDataRow> articleCutPartRows, Map<String,String> articleNameCache) {
        List<ShortageRecord> linked = linkedShortageRecordsForRun(target, cutting, shortageRows,
                runsById, articleCutPartRows, articleNameCache);
        if (linked.isEmpty()) return "—";
        return linked.stream().anyMatch(x -> x.getRemainingShortage() > 0.000001) ? "OPEN" : "RESOLVED";
    }

    private double calculateOpenDamageQuantity(ProductionRun target, boolean cutting,
            List<ShortageRecord> shortageRows, Map<Long,ProductionRun> runsById,
            List<MasterDataRow> articleCutPartRows, Map<String,String> articleNameCache) {
        if (target == null || target.getId() == null) return 0d;
        if (cutting) {
            return shortageRows.stream()
                    .filter(x -> Objects.equals(Objects.toString(x.getSourceRunKey(), ""), target.getId().toString()))
                    .mapToDouble(ShortageRecord::getRemainingShortage).sum();
        }

        LocalDate targetDate = planningDate(target);
        String targetPlan = plan(target.getSfKey());
        String targetSl = sl(target.getSfKey());
        String targetArticle = cleanArticle(target.getArticleCode());
        String targetSfPart = Objects.toString(target.getComponentName(), "").trim();
        if (targetDate == null || targetSfPart.isBlank()) return 0d;

        double totalMetres = 0d;
        Set<Long> countedShortages = new HashSet<>();
        for (ShortageRecord shortage : shortageRows) {
            if (shortage.getId() == null || !countedShortages.add(shortage.getId())) continue;
            ProductionRun source = null;
            try { source = runsById.get(Long.valueOf(Objects.toString(shortage.getSourceRunKey(), "").trim())); }
            catch (Exception ignored) { }
            if (source == null || !Objects.toString(source.getComponentName(), "").startsWith("CUTTING: ")) continue;
            if (!cleanArticle(source.getArticleCode()).equalsIgnoreCase(targetArticle)) continue;
            if (!Objects.equals(planningDate(source), targetDate)) continue;
            if (!samePlanningToken(plan(source.getSfKey()), targetPlan)) continue;
            if (!samePlanningToken(sl(source.getSfKey()), targetSl)) continue;

            String cuttingPart = source.getComponentName().substring("CUTTING: ".length()).trim();
            String articleName = resolvePlanningArticleName(source, articleNameCache);
            if (articleName.isBlank()) continue;
            Map<String,String> masterRow = findArticleCutPartMasterRow(articleCutPartRows, articleName, cuttingPart, targetSfPart);
            if (masterRow == null) continue;

            String sizeSide = Objects.toString(shortage.getSizeSide(), "").trim().toUpperCase(Locale.ROOT);
            if (sizeSide.isBlank()) continue;
            double lengthMm = parsePositiveNumber(masterRow.get("length" + sizeSide));
            if (lengthMm <= 0d) continue;
            totalMetres += shortage.getRemainingShortage() * lengthMm / 1000d;
        }
        return round(totalMetres);
    }

    /**
     * A125: damage belongs only to the production run that created the shortage.
     * Never aggregate shortages from other runs merely because Article, Plan, SL,
     * Cutting Part or SF Part happen to match. This also prevents an old shortage
     * from appearing as fresh damage on every later production entry.
     *
     * Cutting damage is shown in pieces. Falzoni damage is calculated only from
     * shortage records whose sourceRunKey is this exact Falzoni run ID, then
     * converted to metres using that run's Article/Cutting Part/SF Part master data.
     */
    private double calculateDamageQuantity(ProductionRun target, boolean cutting,
            List<ShortageRecord> shortageRows, Map<Long,ProductionRun> runsById,
            List<MasterDataRow> articleCutPartRows, Map<String,String> articleNameCache) {
        if (target == null || target.getId() == null) return 0d;
        String exactRunId = target.getId().toString();
        List<ShortageRecord> createdByThisRun = shortageRows.stream()
                .filter(x -> Objects.equals(Objects.toString(x.getSourceRunKey(), "").trim(), exactRunId))
                .filter(x -> !"DELETED".equalsIgnoreCase(Objects.toString(x.getStatus(), "")))
                .toList();

        // Cutting is where the shortage is first measurable: compare the planned
        // size/side pieces with the accepted pieces recorded at Cutting completion.
        // Preserve the original shortage quantity so later resolution does not erase
        // the historical damage on the Cutting production row.
        if (cutting) {
            return round(createdByThisRun.stream()
                    .mapToDouble(ShortageRecord::getOriginalShortage).sum());
        }

        // Falzoni runs precede Cutting, so they cannot create the shortage record.
        // Once Cutting determines it, reflect the same shortage on the matching
        // Falzoni production row, converted from pieces to metres using master length.
        // Match the exact production identity (Article + planning date + Plan + SL),
        // the SF Part's master association, and the same supplementary-cycle token.
        LocalDate targetDate = planningDate(target);
        String targetPlan = plan(target.getSfKey());
        String targetSl = sl(target.getSfKey());
        String targetArticle = cleanArticle(target.getArticleCode());
        String sfPart = Objects.toString(target.getComponentName(), "").trim();
        if (targetDate == null || sfPart.isBlank()) return 0d;
        String targetArticleName = resolvePlanningArticleName(target, articleNameCache);
        if (targetArticleName.isBlank()) return 0d;
        Long targetSupplementaryId = supplementaryShortageId(target.getSfKey());

        double totalMetres = 0d;
        Set<Long> counted = new HashSet<>();
        for (ShortageRecord shortage : shortageRows) {
            if (shortage.getId() == null || !counted.add(shortage.getId())) continue;
            if ("DELETED".equalsIgnoreCase(Objects.toString(shortage.getStatus(), ""))) continue;
            ProductionRun sourceCutting = null;
            try {
                sourceCutting = runsById.get(Long.valueOf(
                        Objects.toString(shortage.getSourceRunKey(), "").trim()));
            } catch (Exception ignored) { }
            if (sourceCutting == null
                    || !Objects.toString(sourceCutting.getComponentName(), "").startsWith("CUTTING: ")) continue;
            if (!cleanArticle(sourceCutting.getArticleCode()).equalsIgnoreCase(targetArticle)) continue;
            if (!Objects.equals(planningDate(sourceCutting), targetDate)) continue;
            if (!samePlanningToken(plan(sourceCutting.getSfKey()), targetPlan)) continue;
            if (!samePlanningToken(sl(sourceCutting.getSfKey()), targetSl)) continue;
            if (!Objects.equals(supplementaryShortageId(sourceCutting.getSfKey()), targetSupplementaryId)) continue;

            String cuttingPart = sourceCutting.getComponentName().substring("CUTTING: ".length()).trim();
            Map<String,String> masterRow = findArticleCutPartMasterRow(
                    articleCutPartRows, targetArticleName, cuttingPart, sfPart);
            if (masterRow == null) continue;
            String sizeSide = Objects.toString(shortage.getSizeSide(), "").trim().toUpperCase(Locale.ROOT);
            if (sizeSide.isBlank()) continue;
            double lengthMm = parsePositiveNumber(masterRow.get("length" + sizeSide));
            if (lengthMm <= 0d) continue;
            totalMetres += shortage.getOriginalShortage() * lengthMm / 1000d;
        }
        return round(totalMetres);
    }

    private boolean samePlanningToken(String source, String target) {
        String a = Objects.toString(source, "").trim();
        String b = Objects.toString(target, "").trim();
        // A blank token on both records is a valid match; a missing token on
        // either side must not accidentally join different plan/SL records.
        return a.equalsIgnoreCase(b);
    }

    private String resolvePlanningArticleName(ProductionRun source, Map<String,String> cache) {
        LocalDate date = planningDate(source);
        if (date == null) return "";
        String key = date + "|" + cleanArticle(source.getArticleCode()).toUpperCase(Locale.ROOT)
                + "|" + plan(source.getSfKey()).toUpperCase(Locale.ROOT)
                + "|" + sl(source.getSfKey()).toUpperCase(Locale.ROOT);
        return cache.computeIfAbsent(key, ignored -> planningRecords
                .findByPlanDateAndArticleCodeOrderByPlanNoAscSlNoAscSizeAsc(date, source.getArticleCode()).stream()
                .filter(x -> plan(source.getSfKey()).isBlank() || x.getPlanNo().equalsIgnoreCase(plan(source.getSfKey())))
                .filter(x -> sl(source.getSfKey()).isBlank() || x.getSlNo().equalsIgnoreCase(sl(source.getSfKey())))
                .map(PlanningRecord::getArticle).filter(Objects::nonNull).findFirst().orElse(""));
    }

    private Map<String,String> findArticleCutPartMasterRow(List<MasterDataRow> rows, String article,
            String cuttingPart, String sfPart) {
        for (MasterDataRow row : rows) {
            try {
                Map<String,String> data = mapper.readValue(row.getRowData(), new TypeReference<Map<String,String>>() {});
                if (!article.equalsIgnoreCase(Objects.toString(data.get("article"), "").trim())) continue;
                if (!cuttingPart.equalsIgnoreCase(Objects.toString(data.get("cuttingParts"), "").trim())) continue;
                for (int i = 1; i <= 7; i++) {
                    if (sfPart.equalsIgnoreCase(Objects.toString(data.get("sfPart" + i), "").trim())) return data;
                }
            } catch (Exception ignored) { }
        }
        return null;
    }

    private double parsePositiveNumber(String value) {
        try { return Math.max(0d, Double.parseDouble(Objects.toString(value, "0").replace(",", "").trim())); }
        catch (Exception ignored) { return 0d; }
    }

    private TimeStudyStandard findStandard(List<TimeStudyStandard> list,ProductionRun r,boolean cutting){String type=cutting?"CUTTING":"SF";String part=Objects.toString(r.getComponentName(),"").replaceFirst("^CUTTING: ","").trim();String art=cleanArticle(r.getArticleCode());return list.stream().filter(s->s.getPartType().equalsIgnoreCase(type)&&s.getPartName().equalsIgnoreCase(part)&&(s.getArticleCode().equalsIgnoreCase(art)||s.getArticleCode().equalsIgnoreCase(r.getArticleCode()))).findFirst().orElse(null);}
    private long idleOverlap(List<MachineIdle> list,String machine,LocalDateTime from,LocalDateTime to){
        List<LocalDateTime[]> intervals=new ArrayList<>();
        for(MachineIdle x:list){if(!Objects.toString(x.getMachine(),"").equalsIgnoreCase(Objects.toString(machine,""))||x.getStartAt()==null)continue;
            LocalDateTime end=x.getEndAt()==null?LocalDateTime.now(ZoneId.of("Asia/Kolkata")):x.getEndAt();
            LocalDateTime s=max(x.getStartAt(),from),e=min(end,to);if(e.isAfter(s))intervals.add(new LocalDateTime[]{s,e});}
        intervals.sort(Comparator.comparing(a->a[0]));long total=0;LocalDateTime s=null,e=null;
        for(LocalDateTime[] pair:intervals){if(s==null){s=pair[0];e=pair[1];}else if(!pair[0].isAfter(e)){e=max(e,pair[1]);}else{total+=Duration.between(s,e).getSeconds();s=pair[0];e=pair[1];}}
        if(s!=null)total+=Duration.between(s,e).getSeconds();return total;
    }
    /**
     * Extract the explicit shortage ID from a supplementary SF key. The ID is
     * the authoritative relationship for both supplementary Falzoni and
     * supplementary Cutting runs; do not infer the relationship from plan date,
     * plan number, SL number, or article text.
     */
    private Long supplementaryShortageId(String sfKey) {
        Matcher matcher = Pattern.compile("(?:^|[^A-Za-z0-9])SUPP-(\\d+)(?=$|[^0-9])")
                .matcher(Objects.toString(sfKey, ""));
        if (!matcher.find()) return null;
        try { return Long.valueOf(matcher.group(1)); }
        catch (NumberFormatException ignored) { return null; }
    }

    private LocalDate planningDate(ProductionRun r){String k=Objects.toString(r.getSfKey(),"");Matcher m=Pattern.compile("^(?:CUT_)?(\\d{4}-\\d{2}-\\d{2})").matcher(k);try{if(m.find())return LocalDate.parse(m.group(1));}catch(Exception ignored){}return r.getStartAt()==null?null:r.getStartAt().toLocalDate();}
    private String cleanArticle(String s){return Objects.toString(s,"").replaceFirst("(?i)^P[0-9]+_","");}
    private String plan(String k){Matcher m=Pattern.compile("(?:^|_)PLAN-([^_]+)").matcher(Objects.toString(k,""));return m.find()?m.group(1):"";}
    private String sl(String k){Matcher m=Pattern.compile("(?:^|_)SL-([^_]+)").matcher(Objects.toString(k,""));return m.find()?m.group(1):"";}
    private boolean contains(String a,String b){return Objects.toString(a,"").toLowerCase(Locale.ROOT).contains(b.trim().toLowerCase(Locale.ROOT));}
    private boolean blank(String s){return s==null||s.isBlank();}
    private LocalDateTime min(LocalDateTime a,LocalDateTime b){return a.isBefore(b)?a:b;} private LocalDateTime max(LocalDateTime a,LocalDateTime b){return a.isAfter(b)?a:b;}
    private double round(double x){return Math.round(x*100d)/100d;}
}

package dev.farfield.client.monitor;

import dev.farfield.client.FarFieldConfig;
import java.util.EnumMap;
import java.util.Map;

/** Only edited fields are overlaid onto the latest config; unrelated options are preserved. */
public final class BudgetDraft {
    public enum Field {
        CPU(32,4096,128), GPU(8,FarFieldConfig.MAX_GPU_MEMORY_MIB,64), NODES(0,FarFieldConfig.MAX_RESIDENT_TILES,1024), DISTANCE(8,2048,16), PIXELS(8,512,1), VISIBLE_DISTANCE(8,2048,1);
        public final int min, max, step;
        Field(int min,int max,int step) { this.min=min;this.max=max;this.step=step; }
        int read(FarFieldConfig config) { return switch(this) {
            case CPU -> config.maxCpuMemoryMiB(); case GPU -> config.gpuBudgetMiB();
            case NODES -> config.maxResidentTiles(); case DISTANCE -> config.distanceChunks(); case PIXELS -> config.lodPixels();
            case VISIBLE_DISTANCE -> config.visibleDistanceChunks();
        }; }
    }
    private final Map<Field,String> values = new EnumMap<>(Field.class);
    private FarFieldConfig original;
    public BudgetDraft(FarFieldConfig config) { reset(config); }
    public void reset(FarFieldConfig config) { original=config;for(var field:Field.values()) values.put(field,Integer.toString(field.read(config))); }
    public void set(Field field,String value) { values.put(field,value); }
    public String text(Field field) { return values.get(field); }
    public int originalValue(Field field) { return field.read(original); }
    public int value(Field field) { try { return Integer.parseInt(text(field)); } catch(NumberFormatException error) { return -1; } }
    public boolean valid(Field field) { int n=value(field);return n>=field.min&&n<=field.max&&(field!=Field.NODES||n==0||n>=64); }
    public boolean valid() { for(var field:Field.values())if(!valid(field))return false;return true; }
    public boolean changed(Field field) { return !valid(field)||value(field)!=field.read(original); }
    public boolean dirty() { for(var field:Field.values())if(changed(field))return true;return false; }
    public void step(Field field,int direction) {
        int n=valid(field)?value(field):field.read(original);
        set(field,Integer.toString(Math.clamp(n+direction*field.step,field.min,field.max)));
    }
    public void preset(boolean maximum) {
        set(Field.CPU,maximum?"4096":"2048");set(Field.GPU,maximum?"2048":"1024");set(Field.NODES,"0");
    }
    private int merge(Field field,FarFieldConfig latest) { return changed(field)?value(field):field.read(latest); }
    public FarFieldConfig applyTo(FarFieldConfig latest) {
        if(!valid())throw new IllegalStateException("Invalid budget draft");
        return new FarFieldConfig(merge(Field.DISTANCE,latest),merge(Field.NODES,latest),merge(Field.CPU,latest),
                latest.sectionsPerTick(),latest.refreshSeconds(),latest.enabled(),latest.captureEnabled(),
                latest.ssaoEnabled(),latest.ssaoStrength(),merge(Field.GPU,latest),merge(Field.PIXELS,latest),latest.preferOit(),
                merge(Field.VISIBLE_DISTANCE,latest),latest.seedPreview());
    }
}

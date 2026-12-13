package de.example.opsuc;

/**
 * Auto Tripple (Combat): Sprint-Hit mit dem Totem, ein Crystal direkt neben dem Gegner schleudert ihn hoch, Schwertschlag
 * in der Luft, dann Obsidian unter ihm und zwei Crystals. Bei Bedarf läuft das Modul selbst zum Gegner.
 */
public final class AutoTripple extends CrystalCombo {

    /** Anderer Name als in 5.9.0, damit das dort gespeicherte "an" nicht übernommen wird. */
    public final Setting.Toggle ownAim = add(new Setting.Toggle("I aim myself", false));
    public final Setting.Slider gap = add(new Setting.Slider("Obsidian distance from enemy (blocks)", 0, 2.4, 0.2, 2.0));

    public final Setting.Toggle totemHit = hitPage.add(new Setting.Toggle("First hit: sprint hit with totem", true));
    public final Setting.Toggle airHit = hitPage.add(new Setting.Toggle("Hit enemy in the air", true));
    public final Setting.Slider hitDist = hitPage.add(new Setting.Slider("First hit distance (blocks)", 0.8, 2.5, 0.1, 1.3));

    public final Setting.Page walkPage = add(new Setting.Page("Walk", "Runs to the enemy when they are too far away"));
    public final Setting.Toggle walk = walkPage.add(new Setting.Toggle("Walk to enemy", true));
    public final Setting.Slider walkMax = walkPage.add(new Setting.Slider("Max. distance", 3, 12, 0.5, 6));

    public AutoTripple() {
        super("Auto Tripple", "Triple tap: totem sprint hit, crystal next to the enemy, hit in the air, two crystals below them", 1, 2);
    }

    @Override
    protected boolean totemSprintHit() { return totemHit.get(); }

    @Override
    protected boolean ownAim() { return ownAim.get(); }

    @Override
    protected double obsidianGap() { return gap.get(); }

    /** Zielst du selbst, bestimmst du den Platz: ohne Vorausberechnung und ohne Laufen. */
    @Override
    protected boolean pattern() { return !ownAim.get(); }

    @Override
    protected boolean hitInAir() { return airHit.get(); }

    @Override
    protected double hitDistance() { return hitDist.get(); }

    @Override
    protected double walkRange() { return walk.get() && !ownAim.get() ? walkMax.get() : 0; }
}
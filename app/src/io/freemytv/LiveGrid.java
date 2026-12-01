package io.freemytv;

import android.view.View;
import android.widget.AdapterView;
import android.widget.GridView;

/**
 * Live TV (this fork): a GridView's selected card drawn as focused (light and larger) while the grid has the focus.
 * GridView draws no focus on its cards by itself, and recycles them as it scrolls.
 */
final class LiveGrid {
    private LiveGrid() {}

    private static final int R_LAST = 0x7f0f0003;

    static void wire(GridView grid) {
        grid.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                mark(grid, view);
            }

            @Override public void onNothingSelected(AdapterView<?> parent) {
                mark(grid, null);
            }
        });
        grid.setOnFocusChangeListener((v, has) -> mark(grid, grid.getSelectedView()));
    }

    private static void mark(GridView grid, View view) {
        Object last = grid.getTag(R_LAST);
        if (last instanceof View && last != view) LiveUi.focusCard((View) last, false);
        if (view != null) LiveUi.focusCard(view, grid.hasFocus());
        grid.setTag(R_LAST, view);
    }

    /** From getView: a recycled card shows the state of its new position right away. */
    static void bind(GridView grid, View card, int position) {
        boolean on = grid.hasFocus() && position == grid.getSelectedItemPosition();
        card.animate().cancel();
        LiveUi.focusCard(card, on);
        card.setScaleX(on ? 1.06f : 1f);
        card.setScaleY(on ? 1.06f : 1f);
        if (on) grid.setTag(R_LAST, card);
    }
}

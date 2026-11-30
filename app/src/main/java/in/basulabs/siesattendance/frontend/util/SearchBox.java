package in.basulabs.siesattendance.frontend.util;

import android.content.Context;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;

import androidx.annotation.NonNull;

/**
 * The keyboard's Search key on a search box that filters as you type.
 * <p>
 * Such a box has nothing left to do when Search is pressed, and left to itself the key was a
 * crash. Many keyboards send Search as an Enter key press as well as an editor action, and a
 * {@link android.widget.TextView} with no listener answers Enter by moving focus to the next
 * view down. With matches on screen that view is a row of the list beneath, which the focus
 * search finds but which cannot take focus, and TextView throws "focus search returned a view
 * that wasn't able to take focus!" from {@code onKeyUp}. With no matches there was no such row,
 * which is why searching for gibberish did not crash. This takes the key, puts the keyboard
 * away and leaves focus where it is.
 */
public final class SearchBox {

	private SearchBox() {
	}

	/** Makes the Search (or Enter) key on {@code box} close the keyboard and do nothing else. */
	public static void closeKeyboardOnSearch(@NonNull EditText box) {

		box.setOnEditorActionListener((view, actionId, event) -> {

			boolean search = actionId == EditorInfo.IME_ACTION_SEARCH
					|| actionId == EditorInfo.IME_ACTION_DONE;
			boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER;

			if (!search && !enter) {
				return false;
			}

			// Enter arrives as a down and an up; both are taken, and the keyboard goes once.
			if (search || event.getAction() == KeyEvent.ACTION_UP) {
				InputMethodManager keyboard = (InputMethodManager)
						view.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);

				if (keyboard != null) {
					keyboard.hideSoftInputFromWindow(view.getWindowToken(), 0);
				}
			}
			return true;
		});
	}
}

package com.stackbot.game;

import android.app.Activity;
import android.os.Bundle;
import android.view.WindowManager;

/** Тестовая игра для проверки StackBot. */
public class GameActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(new GameView(this));
    }
}

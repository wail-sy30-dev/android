package org.telegram.messenger;

import org.telegram.messenger.regular.BuildConfig;

public class ApplicationLoaderImpl extends ApplicationLoader {
    @Override
    protected String onGetApplicationId() {
        return BuildConfig.APPLICATION_ID;
    }

    @Override
    protected IMapsProvider onCreateMapsProvider() {
        if (desu.inugram.helpers.maps.MapsHelper.hasOsmdroid
                && desu.inugram.InuConfig.MAP_PROVIDER.getValue() == desu.inugram.InuConfig.MapProviderItem.OSM_LITE) {
            return desu.inugram.helpers.maps.MapsHelper.newOsmdroidProvider();
        }
        return super.onCreateMapsProvider();
    }
}

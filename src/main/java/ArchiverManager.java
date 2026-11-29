import model.VodRecord;
import storage.JsonDatabaseManager;
import storage.UploadLimitManager;
import twitch.DownloaderService;
import youtube.YouTubeUploadService;
import com.google.api.services.youtube.YouTube;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class ArchiverManager {

    private DownloaderService downloader;
    private YouTubeUploadService uploader;
    private YouTube youtube;
    private final UploadLimitManager uploadLimitManager;

    private final Path videoDescriptionFilePath;

    private String defaultTemplate;

    public ArchiverManager() throws Exception{
        this.uploadLimitManager = new UploadLimitManager();

        videoDescriptionFilePath = JsonDatabaseManager.getUserFolderPath()
                .resolve(JsonDatabaseManager.currentChannelName() + "VideoDescription.txt");
    }

    public void setDownloader(DownloaderService downloader){ this.downloader=downloader; }
    public void setYoutube(YouTube youtube){ this.youtube=youtube; }
    public void setUploader(YouTubeUploadService uploader){ this.uploader=uploader; }

    public void createDefaultDescriptionFileOnFirstLaunch(){
        try {
            if(!Files.exists(videoDescriptionFilePath) || Files.size(videoDescriptionFilePath) <= 0){
                defaultTemplate = """
                        {title}

                        Date: {date}
                        VOD Link: {vodUrl}
                        Channel link: {channelUrl}
                        """;
                Files.writeString(videoDescriptionFilePath, defaultTemplate);
            }
        } catch (Exception e){
            System.err.println("Error: " + e);
        }
    }

    public void start() {

        List<VodRecord> vods = JsonDatabaseManager.loadVods();

        System.out.println("\nStarting archiving process...");
        System.out.println("Total VODs: " + vods.size());

        System.out.println("Uploads remaining today: " + getRemainingUploads());

        //from the oldest stream to the newest
        for(int i = vods.size() - 1; i >= 0; i--){
            VodRecord vod = vods.get(i);
            try {
                // Already uploaded
                if (vod.isUploaded()) {
                    continue;
                }
                if (!uploadLimitManager.canUpload()) {
                    System.out.println("Daily upload limit reached (6 videos).");
                    break;
                }

                String id = vod.getId();

                Path videoPath = JsonDatabaseManager.getUserFolderPath().resolve(id + ".mp4");

                // Download if necessary
                if (!vod.isDownloaded() || !Files.exists(videoPath)){

                    System.out.println("\nDownloading: " + id);

                    boolean downloadResult =
                            downloader.startTwitchDownloaderCLI(id);

                    if (!downloadResult) {
                        System.err.println("Download failed: " + id);
                        continue;
                    }
                }

                // Check downloaded file
                if (!Files.exists(videoPath)) {
                    System.err.println("Video file not found: " + id);
                    continue;
                }

                // Upload to YouTube
                System.out.println("\nUploading: " + id);

                String fullTitle = vod.getTitle();
                String streamDate = getStreamDate(vod.getCreatedAt());
                String youtubeTitle = createYouTubeTitle(fullTitle, streamDate);

                String description = createDescription(fullTitle, vod, streamDate);

                String youtubeId = uploader.uploadVideo(youtube, videoPath.toString(), youtubeTitle, description);

                if(youtubeId != null && !youtubeId.isBlank()){

                    JsonDatabaseManager.updateUploadedStatus(id, true);
                    uploadLimitManager.registerSuccessfulUpload();

                    System.out.println("Upload completed: " + youtubeId);
                    System.out.println("Uploads remaining today: " + getRemainingUploads());

                } else {
                    System.err.println("Upload failed: " + id);
                }
            } catch (Exception e) {

                System.err.println("Error processing VOD " + vod.getId()
                );

                e.printStackTrace();
            }
        }

        System.out.println("\nArchiving process finished!");
    }

    private String getStreamDate(String createdAt){
        if (createdAt == null || createdAt.isBlank()) {
            return "Unknown date";
        }

        try {
            return OffsetDateTime.parse(createdAt)
                    .atZoneSameInstant(ZoneId.systemDefault())
                    .toLocalDate()
                    .format(DateTimeFormatter.ofPattern("dd.MM.yyyy"));
        } catch (Exception e) {
            return "Unknown date";
        }
    }

    private String createYouTubeTitle(String fullTitle, String streamDate){

        String shortDate;

        if ("Unknown date".equals(streamDate)) {shortDate = "Unknown date";
        } else {
            shortDate = streamDate.substring(0, 6) + streamDate.substring(8);
        }

        String prefix = "(" + shortDate + ") ";
        int maxTitleLength = 100 - prefix.length();

        if (fullTitle.length() > maxTitleLength) {
            fullTitle = fullTitle.substring(0, maxTitleLength);
        }

        return prefix + cleanYouTubeText(fullTitle);
    }

    private String createDescription(String fullTitle, VodRecord vod, String streamDate) {
        String defaultDescription = cleanYouTubeText(fullTitle)
                + "\n\nDate: " + streamDate
                + "\nVOD Link: " + shortenUrl(vod.getUrl())
                + "\nChannel link: " + shortenUrl(vod.getChannelUrl())
                + "\n\n";

        if(videoDescriptionFilePath == null) { return defaultDescription; }

        try {
            if(!Files.exists(videoDescriptionFilePath)){
                defaultTemplate = """
                        {title}

                        Date: {date}
                        VOD Link: {vodUrl}
                        Channel link: {channelUrl}
                        """;
                Files.writeString(videoDescriptionFilePath, defaultTemplate);

                return defaultDescription;
            }

            if(Files.size(videoDescriptionFilePath) == 0) { return defaultDescription; }

            String template = Files.readString(videoDescriptionFilePath);

            Map<String, String> values = new LinkedHashMap<>();
            values.put("title", cleanYouTubeText(fullTitle));
            values.put("date", Objects.toString(streamDate, ""));
            values.put("vodUrl", shortenUrl(vod.getUrl()));
            values.put("channelUrl", shortenUrl(vod.getChannelUrl()));
            values.put("id", vod != null ? Objects.toString(vod.getId(), "") : "");

            for(Map.Entry<String, String> entry : values.entrySet()){
                String placeholder = "{" + entry.getKey() + "}";
                template = template.replace(placeholder, entry.getValue());
            }

            return template;

        } catch (IOException e){
            System.err.println("Cannot read description template, used default: " + e.getMessage());

            return defaultDescription;
        }
    }

    private String cleanYouTubeText(String text) {
        if(text == null){
            return "";
        }
        return text
                .replace("<", "(")
                .replace(">", ")");
//                .replace("|", "-");
    }

    private String shortenUrl(String url){
        if(url == null || url.isBlank()){
            return "";
        }
        return url
                .replace("https://", "")
                .replace("http://", "")
                .replace("www.", "");
    }

    private int getRemainingUploads() {
        try {
            return uploadLimitManager.getRemainingUploads();
        } catch (Exception e) {
            System.err.println("Cannot read daily upload limit: " + e.getMessage());
            return 0;
        }
    }
}
package com.hypo.appstoreprice.pojo.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * get app list req dto
 *
 * @author hypo
 * @date 2025-09-17
 */
@Data
public class GetAppListReqDTO {

    /**
     * area code
     */
    @NotBlank(message = "areaCode can not be blank")
    @Pattern(regexp = "(?i)us|cn|tw|hk|jp|kr|ph|tr|ng|in|pk|br|eg|au", message = "areaCode must be a supported area code")
    private String areaCode;

    /**
     * app name
     */
    @NotBlank(message = "appName can not be blank")
    @Size(max = 20, message = "appName length must be less than or equal to 20")
    private String appName;

}
